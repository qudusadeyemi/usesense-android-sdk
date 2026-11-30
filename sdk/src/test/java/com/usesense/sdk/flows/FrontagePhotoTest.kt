package com.usesense.sdk.flows

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The frontage photo capture (HaA spec SDK-4: "fix the Android camera intent
 * that returns no file").
 *
 * The old launch sent a bare ACTION_IMAGE_CAPTURE and read `result.data.data`.
 * A camera app given no output file returns a thumbnail and no URI, so that
 * was always null and the photo was dropped. These tests pin the fix: the
 * capture intent names a file, that file is writable by another app through
 * the SDK's FileProvider, and what the camera wrote is what gets read back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FrontagePhotoTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun freshProvider() {
        // FileProvider caches its roots per authority in a static map, and
        // Robolectric gives every test a new cache directory.
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null)
        (cache as MutableMap<*, *>).clear()
    }

    @Test
    fun `the capture intent names an output file`() {
        val file = FrontagePhoto.newCaptureFile(app)
        val uri = FrontagePhoto.uriFor(app, file)

        val intent = ActivityResultContracts.TakePicture().createIntent(app, uri)

        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
        @Suppress("DEPRECATION")
        val output = intent.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT)
        assertNotNull("without EXTRA_OUTPUT the camera returns no file", output)
        assertEquals(uri, output)
    }

    @Test
    fun `the output is a content URI on the SDK's own provider, inside the cache`() {
        val file = FrontagePhoto.newCaptureFile(app)
        val uri = FrontagePhoto.uriFor(app, file)

        assertEquals("content", uri.scheme)
        assertEquals("${app.packageName}.usesense.fileprovider", uri.authority)
        assertTrue(file.exists())
        assertTrue(file.path.startsWith(File(app.cacheDir, "usesense/captures").path))
        // A file:// URI would crash the launch on Android 7+ (FileUriExposedException).
        assertFalse(uri.toString().startsWith("file:"))
    }

    @Test
    fun `what the camera writes through the URI is the file the SDK reads`() {
        val file = FrontagePhoto.newCaptureFile(app)
        val uri = FrontagePhoto.uriFor(app, file)
        val photo = ByteArray(2048) { (it % 251).toByte() }

        // The camera app's side of the hand-off.
        app.contentResolver.openOutputStream(uri)!!.use { it.write(photo) }

        assertTrue(FrontagePhoto.wasCaptured(saved = true, file = file))
        assertArrayEquals(photo, file.readBytes())
        assertArrayEquals(photo, app.contentResolver.openInputStream(Uri.fromFile(file))!!.use { it.readBytes() })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a full camera frame is uploaded as a smaller JPEG`() {
        val file = FrontagePhoto.newCaptureFile(app)
        val frame = Bitmap.createBitmap(3200, 2400, Bitmap.Config.ARGB_8888)
        file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 95, it) }

        val upload = FrontagePhoto.prepareUpload(app, Uri.fromFile(file))

        assertEquals("image/jpeg", upload.mimeType)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(upload.bytes, 0, upload.bytes.size, bounds)
        assertEquals(1600, bounds.outWidth)
        assertEquals(1200, bounds.outHeight)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a photo taken on its side is turned upright before upload`() {
        // Re-encoding drops the EXIF orientation, so the pixels are rotated.
        val file = FrontagePhoto.newCaptureFile(app)
        val frame = Bitmap.createBitmap(3200, 2400, Bitmap.Config.ARGB_8888)
        file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }

        val upload = FrontagePhoto.prepareUpload(app, Uri.fromFile(file))

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(upload.bytes, 0, upload.bytes.size, bounds)
        assertEquals(1200, bounds.outWidth)
        assertEquals(1600, bounds.outHeight)
    }

    @Test
    fun `a cancelled or empty capture is not a photo`() {
        val file = FrontagePhoto.newCaptureFile(app)
        assertFalse("the camera app was dismissed", FrontagePhoto.wasCaptured(saved = false, file = file))
        assertFalse("reported saved but wrote nothing", FrontagePhoto.wasCaptured(saved = true, file = file))
        assertFalse(FrontagePhoto.wasCaptured(saved = true, file = null))
    }

    @Test
    fun `capture files are removed once they are no longer needed`() {
        val file = FrontagePhoto.newCaptureFile(app)
        FrontagePhoto.clear(app)
        assertFalse(file.exists())
    }

    @Test
    fun `the SDK declares its own private file provider`() {
        val info = app.packageManager.resolveContentProvider(FrontagePhoto.authority(app), 0)
        assertNotNull("the SDK FileProvider is declared", info)
        assertFalse(info!!.exported)
        assertTrue(info.grantUriPermissions)
        assertEquals(UseSenseFileProvider::class.java.name, info.name)
    }

    // ── Camera or gallery ────────────────────────────────────────────────────

    @Test
    fun `camera first when it can be launched`() {
        assertEquals(
            FrontagePhoto.Source.CAMERA,
            FrontagePhoto.source(hasCameraApp = true, cameraDeclared = true, cameraGranted = true),
        )
        // An app that does not declare CAMERA may launch the camera app freely.
        assertEquals(
            FrontagePhoto.Source.CAMERA,
            FrontagePhoto.source(hasCameraApp = true, cameraDeclared = false, cameraGranted = false),
        )
    }

    @Test
    fun `asks for the camera when the app declares it but does not hold it`() {
        // Launching ACTION_IMAGE_CAPTURE in this state throws SecurityException.
        assertEquals(
            FrontagePhoto.Source.ASK_CAMERA_PERMISSION,
            FrontagePhoto.source(hasCameraApp = true, cameraDeclared = true, cameraGranted = false),
        )
    }

    @Test
    fun `falls back to the gallery when there is no camera app`() {
        assertEquals(
            FrontagePhoto.Source.GALLERY,
            FrontagePhoto.source(hasCameraApp = false, cameraDeclared = true, cameraGranted = true),
        )
    }

    // ── Upload size ──────────────────────────────────────────────────────────

    @Test
    fun `a camera frame is scaled down, proportions kept`() {
        assertEquals(1600 to 1200, FrontagePhoto.scaledSize(4000, 3000))
        assertEquals(1200 to 1600, FrontagePhoto.scaledSize(3000, 4000))
        assertEquals(1600 to 900, FrontagePhoto.scaledSize(1600, 900))
        assertEquals(800 to 600, FrontagePhoto.scaledSize(800, 600))
    }

    @Test
    fun `the decode subsample never goes below the upload size`() {
        assertEquals(1, FrontagePhoto.sampleSize(1600, 1200))
        assertEquals(1, FrontagePhoto.sampleSize(3000, 2000))
        assertEquals(2, FrontagePhoto.sampleSize(4000, 3000))
        assertEquals(4, FrontagePhoto.sampleSize(8000, 6000))
    }
}
