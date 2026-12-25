package com.usesense.sdk.upload

import com.usesense.sdk.flows.FlowError
import com.usesense.sdk.flows.FlowCopy
import com.usesense.sdk.flows.UploadCopy
import com.usesense.sdk.flows.mergeCopy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure pieces of UPLOAD-v1: policy, progress mapping, image sizes and copy (SPEC section 9). */
class UploadHelpersTest {

    // ── Policy and error classes ──────────────────────────────────────────

    @Test
    fun `backoff is 1, 2 then 4 seconds`() {
        val p = UploadPolicy.DEFAULT
        assertEquals(listOf(1_000L, 2_000L, 4_000L), (1..3).map { p.delayBefore(it, null) })
    }

    @Test
    fun `Retry-After is honoured up to 10 seconds`() {
        val p = UploadPolicy.DEFAULT
        assertEquals(2_000L, p.delayBefore(1, 2_000L))
        assertEquals(10_000L, p.delayBefore(1, 90_000L))
    }

    @Test
    fun `Retry-After reads seconds and HTTP dates`() {
        assertEquals(5_000L, UploadErrors.parseRetryAfter("5"))
        val now = 1_700_000_000_000L
        val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
            .format(java.util.Date(now + 7_000L))
        assertEquals(7_000L, UploadErrors.parseRetryAfter(date, now))
        assertNull(UploadErrors.parseRetryAfter(null))
        assertNull(UploadErrors.parseRetryAfter("soon"))
    }

    private fun status(s: Int) = FlowError(FlowError.Code.UNKNOWN, "x").apply { httpStatus = s }

    @Test
    fun `no response, 5xx and 429 retry, other refusals do not`() {
        assertTrue(UploadErrors.classify(java.io.IOException("reset")) is UploadErrorClass.Retry)
        assertTrue(UploadErrors.classify(FlowError(FlowError.Code.NETWORK_UNAVAILABLE, "offline")) is UploadErrorClass.Retry)
        assertTrue(UploadErrors.classify(status(500)) is UploadErrorClass.Retry)
        assertTrue(UploadErrors.classify(status(503)) is UploadErrorClass.Retry)
        assertEquals(UploadErrorClass.Retry(3_000L), UploadErrors.classify(status(429).apply { retryAfterMs = 3_000L }))
        assertEquals(UploadErrorClass.Fatal, UploadErrors.classify(status(400)))
        assertEquals(UploadErrorClass.Fatal, UploadErrors.classify(status(401)))
        assertEquals(UploadErrorClass.Fatal, UploadErrors.classify(status(422)))
        assertEquals(UploadErrorClass.Fatal, UploadErrors.classify(UploadRetake("blur", null)))
        assertTrue(UploadErrors.classify(UploadTimeoutException(idle = true)) is UploadErrorClass.Retry)
        assertEquals("the budget ending is never re-sent on its own", UploadErrorClass.Fatal, UploadErrors.classify(UploadTimeoutException(idle = false)))
        assertTrue(UploadErrors.isInProgress(FlowError(FlowError.Code.UNKNOWN, "x", "upload_in_progress").apply { httpStatus = 409 }))
        assertFalse(UploadErrors.isInProgress(FlowError(FlowError.Code.UNKNOWN, "x", "not_awaiting").apply { httpStatus = 409 }))
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 8_000L), (1..4).map { UploadPolicy.DEFAULT.inProgressDelay(it) })
    }

    // ── Progress mapping ──────────────────────────────────────────────────

    @Test
    fun `percent and sizes`() {
        assertEquals(0, UploadProgress.percent(0, 0))
        assertEquals(50, UploadProgress.percent(50, 100))
        assertEquals(100, UploadProgress.percent(100, 100))
        assertEquals("1.2 MB", UploadProgress.formatBytes(1_200_000))
        assertEquals("12 MB", UploadProgress.formatBytes(12_000_000))
        assertEquals("340 KB", UploadProgress.formatBytes(340_000))
        assertEquals("900 B", UploadProgress.formatBytes(900))
    }

    @Test
    fun `screen readers hear 25 percent steps`() {
        assertEquals(listOf(0, 0, 25, 50, 75, 100), listOf(0, 24, 25, 60, 99, 100).map(UploadProgress::announceStep))
    }

    @Test
    fun `the sheet bar maps bytes to 0 to 85 percent, then eases toward 97 without reaching it`() {
        assertEquals(0f, UploadProgress.sheetSending(0f), 0.0001f)
        assertEquals(0.425f, UploadProgress.sheetSending(0.5f), 0.0001f)
        assertEquals(0.85f, UploadProgress.sheetSending(1f), 0.0001f)
        assertEquals(0.85f, UploadProgress.sheetChecking(0), 0.0001f)
        val later = UploadProgress.sheetChecking(4_000)
        assertTrue(later > 0.85f && later < 0.97f)
        assertTrue(UploadProgress.sheetChecking(600_000) < 0.97f)
        assertTrue(UploadProgress.sheetChecking(8_000) > later)
    }

    @Test
    fun `the tray summary counts added, sending and waiting`() {
        val s = UploadProgress.summarize(
            listOf(
                UploadState.Done,
                UploadState.Sending(50, 100),
                UploadState.Queued,
                UploadState.Paused,
                UploadState.Failed("x", true),
                UploadState.NeedsRetake("blur", null),
            ),
        )
        assertEquals(1, s.added)
        assertEquals(1, s.sending)
        assertEquals(2, s.waiting)
        assertEquals(2, s.problems)
    }

    @Test
    fun `item states know in flight from finished`() {
        assertTrue(UploadState.Sending(1, 2).inFlight)
        assertTrue(UploadState.Checking.inFlight)
        assertTrue(UploadState.Done.terminal)
        assertTrue(UploadState.NeedsRetake("x", null).terminal)
        assertTrue(UploadState.Failed("x", true).terminal)
        assertFalse(UploadState.Retrying(1).terminal)
    }

    // ── Image prep sizes ──────────────────────────────────────────────────

    @Test
    fun `every kind has its edge and size cap`() {
        assertEquals(2000, ImagePrep.Target.ID_DOCUMENT.maxEdge)
        assertEquals(5 * 1024 * 1024, ImagePrep.Target.ID_DOCUMENT.maxBytes)
        assertEquals(2000, ImagePrep.targetFor(UploadKind.PROOF_OF_ADDRESS).maxEdge)
        assertEquals(1600, ImagePrep.targetFor(UploadKind.FRONTAGE_PHOTO).maxEdge)
        assertEquals(960, ImagePrep.targetFor(UploadKind.DOOR_PHOTO).maxEdge)
        assertEquals(960, ImagePrep.targetFor(UploadKind.DOOR_KEYFRAME).maxEdge)
        assertEquals(ImagePrep.Target.ID_DOCUMENT, ImagePrep.targetFor(UploadKind.DOCUMENT))
        assertEquals(12 * 1024 * 1024, ImagePrep.PDF_MAX_BYTES)
    }

    @Test
    fun `scaled sizes keep proportions and never upscale`() {
        assertEquals(2000 to 1500, ImagePrep.scaledSize(4000, 3000, 2000))
        assertEquals(1200 to 1600, ImagePrep.scaledSize(3000, 4000, 1600))
        assertEquals(800 to 600, ImagePrep.scaledSize(800, 600, 960))
        assertEquals(4, ImagePrep.sampleSize(4000, 3000, 960))
        assertEquals(1, ImagePrep.sampleSize(800, 600, 960))
    }

    @Test
    fun `quality steps down from 80 to 40`() {
        assertEquals(listOf(80, 70, 60, 50, 40), ImagePrep.qualityLadder())
    }

    @Test
    fun `PDF by type, or by name when the type is unknown`() {
        assertTrue(ImagePrep.isPdf("application/pdf"))
        assertTrue(ImagePrep.isPdf(null, "bill.PDF"))
        assertTrue(ImagePrep.isPdf("application/octet-stream", "bill.pdf"))
        assertFalse(ImagePrep.isPdf("image/jpeg", "photo.pdf"))
        assertFalse(ImagePrep.isPdf("image/png"))
    }

    // ── Copy ──────────────────────────────────────────────────────────────

    @Test
    fun `copy defaults are the SPEC words`() {
        val c = UploadCopy()
        assertEquals("Sending your photo", c.sending(UploadCopy.PHOTO))
        assertEquals("Sending your document", c.sending(UploadCopy.DOCUMENT))
        assertEquals("Photo 2 added", c.t("added", "n" to 2))
        assertEquals("Retake photo 3", c.t("retake", "n" to 3))
        assertEquals("1.2 MB of 3.4 MB", c.t("sendingSize", "sent" to "1.2 MB", "total" to "3.4 MB"))
        assertEquals("Couldn't send this photo. Your photo is saved.", c.failed(UploadCopy.PHOTO))
        assertEquals("Finishing your uploads", c.t("waiting"))
        assertEquals("2 added \u00b7 1 sending \u00b7 0 waiting", c.t("summary", "added" to 2, "sending" to 1, "waiting" to 0))
    }

    @Test
    fun `copy overrides win, blanks fall back`() {
        val c = UploadCopy.decode(JSONObject("""{"sending":"Envoi de votre {item}","item_photo":"photo","retry":""}"""))
        assertEquals("Envoi de votre photo", c.sending(UploadCopy.PHOTO))
        assertEquals("Try again", c.t("retry"))
    }

    @Test
    fun `copy upload group decodes from the run's copy and merges`() {
        val high = FlowCopy.decode(JSONObject("""{"upload":{"waiting":"Almost done"}}"""))
        val low = FlowCopy.decode(JSONObject("""{"upload":{"waiting":"Low","retry":"Again"}}"""))
        val merged = mergeCopy(high, low)!!.upload!!
        assertEquals("Almost done", merged.t("waiting"))
        assertEquals("Again", merged.t("retry"))
        assertNull(FlowCopy.decode(JSONObject("{}")).upload)
    }
}
