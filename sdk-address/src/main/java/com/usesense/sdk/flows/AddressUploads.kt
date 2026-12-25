package com.usesense.sdk.flows

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.usesense.sdk.address.AddressCopy
import com.usesense.sdk.upload.ImagePrep
import com.usesense.sdk.upload.UploadCall
import com.usesense.sdk.upload.UploadItem
import com.usesense.sdk.upload.UploadKind
import com.usesense.sdk.upload.UploadOutcome
import com.usesense.sdk.upload.UploadQueue
import com.usesense.sdk.upload.UploadRetake
import com.usesense.sdk.upload.UploadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The address module's shared pieces of the upload experience (UPLOAD-v1). */
internal object AddressUploads {

    /**
     * A vision refusal that asks for a new photo (422 `interior_image`,
     * `not_checked:frontage_blur`) as a retake with the shared wording; an
     * outage (503 `vision_unavailable`) is not a retake: the queue retries it.
     */
    @JvmStatic
    @JvmOverloads
    fun visionRetake(e: Throwable, copy: AddressCopy = AddressCopy.current()): UploadRetake? {
        val refusal = VisionCheck.refusalOf(e)?.takeIf { it.retake } ?: return null
        return UploadRetake((e as? FlowError)?.serverCode ?: refusal.messageKey, VisionCheck.text(refusal, copy))
    }

    /** The refusal behind a retake reason, for the scan's own screens. */
    @JvmStatic
    fun refusalFor(reason: String): VisionCheck.Refusal? = when (reason) {
        VisionCheck.BLUR_FAILED -> VisionCheck.Refusal.BLUR_FAILED
        VisionCheck.INTERIOR -> VisionCheck.Refusal.INTERIOR
        else -> null
    }

    /** A stored photo the server answered `status: failed` for: a retake with the shared words. */
    @JvmStatic
    fun storedOrRetake(response: FlowsClient.UploadDocumentResponse, copy: AddressCopy): FrontageUpload.Stored {
        if (response.status == "failed" || response.documentId.isEmpty()) {
            throw UploadRetake(response.reason ?: "failed", copy.t("door.retake.blur_failed"))
        }
        return FrontageUpload.Stored(response.documentId, DoorVision.decode(response.vision))
    }
}

/**
 * The photos of one door capture (or the three keyframes of one scan), each
 * uploading from the moment it is taken (SPEC section 7: on the shutter,
 * not one by one at "Use these photos"). Keyed by file path; [previews]
 * hold the tray's thumbnails so the files can go once stored.
 */
internal class DoorPhotoUploads(
    private val context: Context,
    private val queue: UploadQueue,
    private val scope: CoroutineScope,
    val kind: UploadKind,
    private val copy: () -> AddressCopy,
    private val send: suspend UploadCall.(ImagePrep.Prepared) -> FrontageUpload.Stored,
) {
    val items = mutableStateMapOf<String, UploadItem<FrontageUpload.Stored>>()
    val previews = mutableStateMapOf<String, ImageBitmap>()

    private val target = ImagePrep.targetFor(kind)

    /** Starts [file]'s upload, or returns the one already running or done for it. */
    fun start(file: File): UploadItem<FrontageUpload.Stored> {
        items[file.path]?.let { existing ->
            val s = existing.state.value
            // A failed one is sent again (its prepared bytes are kept); a running or done one is reused.
            if (s is UploadState.Failed) {
                existing.retry()
                return existing
            }
            if (s !is UploadState.Cancelled && s !is UploadState.NeedsRetake) return existing
        }
        val appContext = context.applicationContext
        val item = queue.enqueue(
            kind = kind,
            prepare = { ImagePrep.prepareImage(appContext, file, target) },
            send = { p -> send(this, p) },
            retakeOf = { e -> AddressUploads.visionRetake(e, copy()) },
        )
        items[file.path] = item
        if (previews[file.path] == null) {
            scope.launch {
                val bmp = withContext(Dispatchers.IO) { ImagePrep.thumbnail(appContext, Uri.fromFile(file), 192) }
                if (bmp != null && items.containsKey(file.path)) previews[file.path] = bmp.asImageBitmap()
            }
        }
        return item
    }

    fun item(file: File): UploadItem<FrontageUpload.Stored>? = items[file.path]

    /** Forgets [file]: its upload stops and its thumbnail goes. The file itself is the caller's. */
    fun drop(file: File) {
        items.remove(file.path)?.cancel()
        previews.remove(file.path)
    }

    fun clear() {
        items.values.forEach { it.cancel() }
        items.clear()
        previews.clear()
    }

    /** Waits for every file's upload (starting any not started) and returns each outcome in order. */
    suspend fun awaitAll(files: List<File>): List<UploadOutcome<FrontageUpload.Stored>> =
        files.map { f -> start(f) }.map { it.await() }
}
