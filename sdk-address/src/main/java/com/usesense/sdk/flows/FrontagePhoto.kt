package com.usesense.sdk.flows

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The frontage photo on a location step: where a camera app writes it, and
 * what is uploaded.
 *
 * A camera app launched with ACTION_IMAGE_CAPTURE returns the full photo only
 * when it is given a file to write to (EXTRA_OUTPUT). Launched without one it
 * returns a thumbnail in the result extras and no URI at all, so a surface
 * that reads `result.data.data` gets null and the photo is lost. The capture
 * therefore always goes to a file this SDK creates, shared with the camera
 * app through [UseSenseFileProvider].
 */
// The platform ExifInterface (named in full below, so the lint suppression
// covers every use) is enough here: it reads from a stream on every supported
// API level (minSdk 28), and the androidx one would be a new dependency.
@SuppressLint("ExifInterface")
internal object FrontagePhoto {

    /** How the photo is taken. */
    enum class Source {
        /** Launch the camera app with an output file. */
        CAMERA,

        /** The app declares CAMERA but does not hold it: ask first. */
        ASK_CAMERA_PERMISSION,

        /** No camera app, or the camera was refused: pick an existing image. */
        GALLERY,
    }

    /**
     * Android refuses ACTION_IMAGE_CAPTURE with a SecurityException when the
     * calling app declares the CAMERA permission and has not been granted it.
     * This SDK's manifest declares CAMERA, so the permission has to be held
     * (or asked for) before the camera app is launched.
     */
    @JvmStatic
    fun source(hasCameraApp: Boolean, cameraDeclared: Boolean, cameraGranted: Boolean): Source = when {
        !hasCameraApp -> Source.GALLERY
        cameraDeclared && !cameraGranted -> Source.ASK_CAMERA_PERMISSION
        else -> Source.CAMERA
    }

    /** Matches the provider's authority in the SDK manifest. */
    @JvmStatic
    fun authority(context: Context): String = "${context.packageName}.usesense.fileprovider"

    /** Matches the path in res/xml/usesense_file_paths.xml. */
    private fun captureDir(context: Context): File = File(context.cacheDir, "usesense/captures")

    private val captureSeq = java.util.concurrent.atomic.AtomicLong()

    /** A new, empty file for the camera app to write the photo into. */
    @JvmStatic
    @JvmOverloads
    fun newCaptureFile(context: Context, prefix: String = "frontage"): File {
        val dir = captureDir(context).apply { mkdirs() }
        // Unique even for two shutters in one millisecond: photos are keyed by path (UPLOAD-v1).
        var file: File
        do {
            file = File(dir, "$prefix-${System.currentTimeMillis()}-${captureSeq.incrementAndGet()}.jpg")
        } while (!file.createNewFile() && file.exists())
        return file
    }

    /** The content URI a camera app can write [file] through. */
    @JvmStatic
    fun uriFor(context: Context, file: File): Uri = FileProvider.getUriForFile(context, authority(context), file)

    /** True when the camera app really wrote a photo. */
    @JvmStatic
    fun wasCaptured(saved: Boolean, file: File?): Boolean = saved && file != null && file.length() > 0L

    /** The capture file behind [uri], when it is one of ours. Null for a gallery pick. */
    @JvmStatic
    fun captureFile(context: Context, uri: Uri): File? {
        if (uri.scheme != "file") return null
        val file = File(uri.path ?: return null)
        return file.takeIf { it.parentFile?.canonicalPath == captureDir(context).canonicalPath }
    }

    /** Removes one capture file: it is only needed until its own upload returns. */
    @JvmStatic
    fun delete(file: File?) {
        if (file != null) runCatching { file.delete() }
    }

    /** A capture file older than this was left behind by a run that is gone. */
    const val STALE_AFTER_MS = 60L * 60L * 1000L

    /**
     * Removes capture files nobody is waiting for: every file except [keep]
     * that is older than [olderThanMs] (0 removes them all). Run when the
     * runner starts, for files a recreated or killed runner left behind, and
     * when it finishes.
     */
    @JvmStatic
    @JvmOverloads
    fun clearStale(
        context: Context,
        keep: File? = null,
        olderThanMs: Long = STALE_AFTER_MS,
        now: Long = System.currentTimeMillis(),
    ) {
        captureDir(context).listFiles()?.forEach { file ->
            if (file.path == keep?.path) return@forEach
            if (now - file.lastModified() >= olderThanMs) runCatching { file.delete() }
        }
    }

    /** Longest edge of the uploaded photo, in pixels. */
    const val MAX_EDGE = 1600
    private const val JPEG_QUALITY = 85

    /** The largest photo this client will send, after re-encoding. */
    const val MAX_UPLOAD_BYTES = 3 * 1024 * 1024

    /** What is sent to the document endpoint. */
    class Upload(val bytes: ByteArray, val mimeType: String)

    /**
     * The size to upload at: the longest edge brought down to [maxEdge],
     * proportions kept. A photo already inside the limit is left as it is.
     */
    @JvmStatic
    fun scaledSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (width <= 0 || height <= 0 || longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }

    /** Largest power-of-two subsample that keeps the longest edge at or above [maxEdge]. */
    @JvmStatic
    fun sampleSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    /**
     * Reads the photo and makes it small enough to upload: a camera's full
     * frame is several megabytes, and base64 adds a third again. Scaled to
     * [MAX_EDGE] and re-encoded as JPEG, turned upright first because the
     * re-encode drops the EXIF orientation.
     *
     * Returns null for anything that is not a photo this client can bound:
     * a file that does not decode as an image, or one still over
     * [MAX_UPLOAD_BYTES] after re-encoding. Nothing is ever uploaded raw, so
     * an arbitrary or oversized file can never reach the server from here.
     */
    @JvmStatic
    @JvmOverloads
    fun prepareUpload(context: Context, uri: Uri, maxEdge: Int = MAX_EDGE, quality: Int = JPEG_QUALITY): Upload? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
        }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null

        val degrees = runCatching {
            resolver.openInputStream(uri)?.use { rotationDegrees(android.media.ExifInterface(it)) }
        }.getOrNull() ?: 0
        val (w, h) = scaledSize(decoded.width, decoded.height, maxEdge)
        val matrix = Matrix().apply {
            postScale(w.toFloat() / decoded.width, h.toFloat() / decoded.height)
            if (degrees != 0) postRotate(degrees.toFloat())
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        val out = ByteArrayOutputStream()
        // A re-encode from pixels: no EXIF (location, device, time) survives it.
        upright.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (upright !== decoded) upright.recycle()
        decoded.recycle()
        return acceptable(out.toByteArray())?.let { Upload(it, "image/jpeg") }
    }

    /** The encoded photo, or null when it is empty or over the cap. */
    @JvmStatic
    @JvmOverloads
    fun acceptable(bytes: ByteArray, maxBytes: Int = MAX_UPLOAD_BYTES): ByteArray? =
        bytes.takeIf { it.isNotEmpty() && it.size <= maxBytes }

    private fun rotationDegrees(exif: android.media.ExifInterface): Int =
        when (
            exif.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL,
            )
        ) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
}
