package com.usesense.sdk.upload

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** One image prep for every upload (SPEC section 6): sizes, rotation, no metadata, PDF caps. Synthetic images only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImagePrepTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun jpeg(w: Int, h: Int, orientation: Int? = null): File {
        val f = File.createTempFile("prep", ".jpg", app.cacheDir)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3366AA.toInt()) }
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        if (orientation != null) {
            ExifInterface(f.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                setAttribute(ExifInterface.TAG_MAKE, "TestMaker")
                saveAttributes()
            }
        }
        return f
    }

    private fun size(bytes: ByteArray): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return o.outWidth to o.outHeight
    }

    @Test
    fun `each kind is scaled to its edge`() {
        val big = jpeg(3200, 2400)
        assertEquals(2000 to 1500, size(ImagePrep.prepareImage(app, big, ImagePrep.Target.ID_DOCUMENT).bytes))
        assertEquals(1600 to 1200, size(ImagePrep.prepareImage(app, big, ImagePrep.Target.FRONTAGE).bytes))
        assertEquals(960 to 720, size(ImagePrep.prepareImage(app, big, ImagePrep.Target.DOOR_PHOTO).bytes))
        val small = jpeg(640, 480)
        assertEquals("never upscaled", 640 to 480, size(ImagePrep.prepareImage(app, small, ImagePrep.Target.ID_DOCUMENT).bytes))
    }

    @Test
    fun `a sideways photo is turned upright and its metadata dropped`() {
        val f = jpeg(1200, 800, ExifInterface.ORIENTATION_ROTATE_90)
        val p = ImagePrep.prepareImage(app, f, ImagePrep.Target.DOOR_PHOTO)
        assertEquals("image/jpeg", p.mimeType)
        assertEquals(640 to 960, size(p.bytes))
        val out = File.createTempFile("out", ".jpg", app.cacheDir).apply { writeBytes(p.bytes) }
        val exif = ExifInterface(out.path)
        assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        val o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        assertTrue(o == ExifInterface.ORIENTATION_UNDEFINED || o == ExifInterface.ORIENTATION_NORMAL)
    }

    @Test
    fun `a file that is not an image needs a retake`() {
        val f = File.createTempFile("bad", ".jpg", app.cacheDir).apply { writeText("not an image") }
        try {
            ImagePrep.prepareImage(app, f, ImagePrep.Target.ID_DOCUMENT)
            fail("expected a retake")
        } catch (e: UploadRetake) {
            assertEquals(ImagePrep.UNREADABLE, e.reason)
        }
    }

    @Test
    fun `a PDF is sent as it is, up to 12 MB`() {
        val pdf = "%PDF-1.4\n%synthetic\n".toByteArray()
        val p = ImagePrep.pdfBytes(pdf, "bill.pdf")
        assertTrue(p.isPdf)
        assertArrayEquals(pdf, p.bytes)
        try {
            ImagePrep.pdfBytes(ByteArray(ImagePrep.PDF_MAX_BYTES + 1), "big.pdf")
            fail("expected too large")
        } catch (e: UploadRetake) {
            assertEquals(ImagePrep.TOO_LARGE, e.reason)
        }
    }
}
