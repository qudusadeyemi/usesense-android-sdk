package com.usesense.sdk.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.R
import com.usesense.sdk.SessionType
import com.usesense.sdk.UseSense
import com.usesense.sdk.UseSenseCallback
import com.usesense.sdk.UseSenseConfig
import com.usesense.sdk.UseSenseError
import com.usesense.sdk.UseSenseResult
import com.usesense.sdk.VerificationRequest
import com.usesense.sdk.ui.illustration.UseSenseIllustrationView
import com.usesense.sdk.ui.illustration.UseSenseIllustrations
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The capture's full-screen primer page (Views) shows the face_intro art in
 * place of its icon tile. With USESENSE_ILLUSTRATION_PNG_DIR set, the page is
 * also written there as a PNG, light and dark.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CapturePageIllustrationTest {
    class HostActivity : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_UseSense)
            super.onCreate(savedInstanceState)
        }
    }

    private lateinit var server: MockWebServer
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private val sessionJson = """
        {"session_id":"ses_1","session_token":"st_1","expires_at":"2099-01-01T00:00:00Z","nonce":"n_1",
         "policy":{"requires_audio":false,"requires_stepup":false},
         "upload":{"max_frames":30,"target_fps":10,"capture_duration_ms":2500},
         "geometric_coherence":{"dual_path_enabled":false,"screen_illumination_enabled":false,
           "on_device_3dmm_required":false,"mesh_binding_challenge":"mbc"},
         "branding":{"display_name":"Acme"}}
    """.trimIndent()

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        CaptureLaunches.clearForTest()
        TokenLedger.clearForTest()
        UseSense.reset()
    }

    @After fun tearDown() {
        server.shutdown()
        CaptureLaunches.clearForTest()
        UseSense.reset()
    }

    private fun primer(dark: Boolean): AppCompatActivity {
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        UseSense.reset()
        UseSense.initialize(app, UseSenseConfig(apiKey = "pk_sandbox_x", baseUrl = server.url("/").toString()))
        server.enqueue(MockResponse().setResponseCode(201).setBody(sessionJson))
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        val fragment = UseSenseFragment.newInstance(VerificationRequest(SessionType.ENROLLMENT)).apply {
            setCallback(object : UseSenseCallback {
                override fun onSuccess(result: UseSenseResult) {}
                override fun onError(error: UseSenseError) {}
                override fun onCancelled() {}
            })
        }
        controller.get().supportFragmentManager.beginTransaction().replace(android.R.id.content, fragment, "capture").commitNow()
        val activity = controller.get()
        val until = System.currentTimeMillis() + 10_000
        while (!(activity.findViewById<View>(R.id.hostedPage)?.visibility == View.VISIBLE &&
                activity.findViewById<View>(R.id.hostedPagePrimary)?.visibility == View.VISIBLE)
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for the primer")
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    @Test
    fun `the primer page shows its illustration in place of the icon tile, light and dark`() {
        val out = System.getenv("USESENSE_ILLUSTRATION_PNG_DIR")?.let { File(it).apply { mkdirs() } }
        for (dark in listOf(false, true)) {
            val activity = primer(dark)
            val art = activity.findViewById<UseSenseIllustrationView>(R.id.hostedPageArt)
            assertEquals(View.VISIBLE, art.visibility)
            assertEquals(UseSenseIllustrations.FACE_INTRO, art.illustrationName)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.hostedPageIcon).visibility)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, art.importantForAccessibility)
            out?.let { dir ->
                val root = activity.window.decorView
                val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bmp))
                File(dir, "capture_primer_${if (dark) "dark" else "light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            activity.finish()
        }
    }
}
