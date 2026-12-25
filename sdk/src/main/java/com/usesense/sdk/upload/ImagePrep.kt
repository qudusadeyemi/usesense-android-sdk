package com.usesense.sdk.upload

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.usesense.sdk.InternalUseSenseApi
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The one image prep every image upload goes through (SPEC section 6):
 * turned upright by EXIF, re-encoded from pixels (so no location or other
 * metadata survives), the longest edge brought down to the kind's limit,
 * JPEG at quality 80, stepping down to 40 only when the kind has a byte cap
 * it would otherwise exceed. A PDF is never re-encoded: it is sent as it is,
 * up to [PDF_MAX_BYTES].
 */
// The platform ExifInterface reads from a stream on every supported API level (minSdk 28).
@SuppressLint("ExifInterface")
@InternalUseSenseApi
object ImagePrep {

    /** Longest edge and byte cap per kind. */
    enum class Target(val maxEdge: Int, val maxBytes: Int) {
        ID_DOCUMENT(2000, 5 * 1024 * 1024),
        PROOF_OF_ADDRESS(2000, 5 * 1024 * 1024),
        FRONTAGE(1600, 4 * 1024 * 1024),
        DOOR_PHOTO(960, 4 * 1024 * 1024),
        KEYFRAME(960, 4 * 1024 * 1024),
    }

    const val QUALITY = 80
    const val MIN_QUALITY = 40
    const val PDF_MAX_BYTES = 12 * 1024 * 1024
    const val PDF_MIME = "application/pdf"
    const val JPEG_MIME = "image/jpeg"

    /** Retake reasons a prep step throws. */
    const val UNREADABLE = "unreadable"
    const val TOO_LARGE = "too_large"

    /** What is sent. [fileName] is for the card and the multipart part. */
    class Prepared(val bytes: ByteArray, val mimeType: String, val width: Int = 0, val height: Int = 0, val fileName: String? = null) {
        val isPdf: Boolean get() = mimeType == PDF_MIME
    }

    /** The target for an upload kind. */
    @JvmStatic
    fun targetFor(kind: UploadKind): Target = when (kind) {
        UploadKind.PROOF_OF_ADDRESS -> Target.PROOF_OF_ADDRESS
        UploadKind.FRONTAGE_PHOTO -> Target.FRONTAGE
        UploadKind.DOOR_PHOTO -> Target.DOOR_PHOTO
        UploadKind.DOOR_KEYFRAME -> Target.KEYFRAME
        else -> Target.ID_DOCUMENT
    }

    /** The size to encode at: the longest edge at most [maxEdge], proportions kept; smaller images unchanged. */
    @JvmStatic
    fun scaledSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (width <= 0 || height <= 0 || longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }

    /** Largest power-of-two subsample that keeps the longest edge at or above [maxEdge]. */
    @JvmStatic
    fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    /** The qualities tried in order: 80, then down by 10 to 40. */
    @JvmStatic
    fun qualityLadder(): List<Int> = (QUALITY downTo MIN_QUALITY step 10).toList()

    /** EXIF orientation to clockwise degrees. */
    @JvmStatic
    fun degreesFor(orientation: Int): Int = when (orientation) {
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

    /** True when the mime type (or, with none, the file name) says PDF. */
    @JvmStatic
    @JvmOverloads
    fun isPdf(mimeType: String?, name: String? = null): Boolean =
        mimeType == PDF_MIME || ((mimeType == null || mimeType == "application/octet-stream") && name?.lowercase()?.endsWith(".pdf") == true)

    private fun orientationOf(context: Context, uri: Uri): Int = runCatching {
        context.contentResolver.openInputStream(uri)?.use {
            degreesFor(
                android.media.ExifInterface(it).getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL,
                ),
            )
        }
    }.getOrNull() ?: 0

    /**
     * Prepares the image at [uri] for [target]. Throws [UploadRetake] with
     * [UNREADABLE] when it does not decode, or [TOO_LARGE] when it is still
     * over the cap at the lowest quality.
     */
    @JvmStatic
    fun prepareImage(context: Context, uri: Uri, target: Target): Prepared {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw UploadRetake(UNREADABLE)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, target.maxEdge) }
        val decoded = runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } }.getOrNull()
            ?: throw UploadRetake(UNREADABLE)
        return encode(decoded, orientationOf(context, uri), target)
    }

    /** As [prepareImage] for a file on the device (a camera capture). */
    @JvmStatic
    fun prepareImage(context: Context, file: File, target: Target): Prepared = prepareImage(context, Uri.fromFile(file), target)

    /** Scales, rotates and encodes [decoded] (recycled here). */
    @JvmStatic
    fun encode(decoded: Bitmap, degrees: Int, target: Target): Prepared {
        val (w, h) = scaledSize(decoded.width, decoded.height, target.maxEdge)
        val matrix = Matrix().apply {
            postScale(w.toFloat() / decoded.width, h.toFloat() / decoded.height)
            if (degrees != 0) postRotate(degrees.toFloat())
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        try {
            for (q in qualityLadder()) {
                val out = ByteArrayOutputStream()
                upright.compress(Bitmap.CompressFormat.JPEG, q, out)
                val bytes = out.toByteArray()
                if (bytes.isNotEmpty() && bytes.size <= target.maxBytes) {
                    return Prepared(bytes, JPEG_MIME, upright.width, upright.height, "photo.jpg")
                }
            }
            throw UploadRetake(TOO_LARGE)
        } finally {
            if (upright !== decoded) upright.recycle()
            decoded.recycle()
        }
    }

    /** A PDF as it is; [TOO_LARGE] over [PDF_MAX_BYTES]. */
    @JvmStatic
    @JvmOverloads
    fun preparePdf(context: Context, uri: Uri, fileName: String? = null): Prepared {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw UploadRetake(UNREADABLE)
        return pdfBytes(bytes, fileName)
    }

    /** The PDF bytes as they are, checked against the cap. */
    @JvmStatic
    @JvmOverloads
    fun pdfBytes(bytes: ByteArray, fileName: String? = null): Prepared {
        if (bytes.isEmpty()) throw UploadRetake(UNREADABLE)
        if (bytes.size > PDF_MAX_BYTES) throw UploadRetake(TOO_LARGE)
        return Prepared(bytes, PDF_MIME, fileName = fileName ?: "document.pdf")
    }

    /**
     * The first page of a PDF as an image, for a document the server must
     * read as a raster (an ID document): rendered up to [Target.maxEdge] on white.
     */
    @JvmStatic
    fun pdfFirstPage(context: Context, uri: Uri, target: Target): Prepared {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw UploadRetake(UNREADABLE)
        val bitmap = try {
            pfd.use { fd ->
                PdfRenderer(fd).use { renderer ->
                    if (renderer.pageCount < 1) throw UploadRetake(UNREADABLE)
                    renderer.openPage(0).use { page ->
                        val (w, h) = scaledSize(page.width * 3, page.height * 3, target.maxEdge)
                        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                            it.eraseColor(Color.WHITE)
                            page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                }
            }
        } catch (e: UploadRetake) {
            throw e
        } catch (_: Throwable) {
            throw UploadRetake(UNREADABLE)
        }
        return encode(bitmap, 0, target)
    }

    /**
     * A document a person chose or scanned: a PDF stays a PDF when [keepPdf]
     * (proof of address), else its first page becomes the image (an ID
     * document); an image is prepared for [target].
     */
    @JvmStatic
    fun prepareDocument(context: Context, uri: Uri, mimeType: String?, fileName: String?, target: Target, keepPdf: Boolean): Prepared =
        if (isPdf(mimeType, fileName)) {
            if (keepPdf) preparePdf(context, uri, fileName) else pdfFirstPage(context, uri, target)
        } else {
            prepareImage(context, uri, target)
        }

    /** A small upright preview for a card or a tray (about [edge] px), or null. */
    @JvmStatic
    @JvmOverloads
    fun thumbnail(context: Context, uri: Uri, edge: Int = 256): Bitmap? = runCatching {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, edge) }
        val bmp = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val degrees = orientationOf(context, uri)
        if (degrees == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
    }.getOrNull()

    /** The display name and size of a picked file, when the provider says. */
    @JvmStatic
    fun describe(context: Context, uri: Uri): Pair<String?, Long?> = runCatching {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            return f.name to f.length()
        }
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE),
            null, null, null,
        )?.use { c ->
            if (!c.moveToFirst()) return@use null to null
            val name = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
            val size = c.getColumnIndex(android.provider.OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) }
            name to size
        } ?: (null to null)
    }.getOrDefault(null to null)
}
