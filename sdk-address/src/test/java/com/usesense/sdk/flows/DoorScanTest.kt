package com.usesense.sdk.flows

import android.content.Context
import android.content.Intent
import com.usesense.sdk.address.AddressDeviceKey
import com.usesense.sdk.door.DoorScanAvailability
import com.usesense.sdk.door.DoorScanProvider
import com.usesense.sdk.door.DoorScanRequest
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * The door scan in the core SDK (haa-phase2b-contract.md): discovery of the
 * optional module, the capability, the scan block, S and its signature, the
 * answer and the resend rules. ARCore never runs here: the module is a fake
 * [DoorScanProvider].
 */
class DoorScanTest {
    private val context: Context = mockk(relaxed = true)

    @After
    fun tearDown() {
        DoorScan.providerOverride = null
        DoorScan.forceAbsent = false
    }

    /** A stand-in for sdk-ar: answers [answers] in turn (the last repeats). */
    class FakeProvider(
        vararg answers: DoorScanAvailability,
        private val depth: Boolean = false,
        private val depthThrows: Boolean = false,
    ) : DoorScanProvider {
        private val queue = ArrayDeque(answers.toList())
        var asked = 0
        val payloadCalls = ArrayList<Triple<String, Int, Map<String, String>>>()

        override fun availability(context: Context): DoorScanAvailability {
            asked++
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }

        override fun supportsDepth(context: Context): Boolean = if (depthThrows) error("no session") else depth
        override fun scanIntent(context: Context, request: DoorScanRequest): Intent = mockk(relaxed = true)
        override fun payload(recording: File, scanId: String, retry: Int, keyframeDocumentIds: Map<String, String>): String {
            payloadCalls += Triple(scanId, retry, keyframeDocumentIds)
            return """{"kind":"door_scan","scan_id":"$scanId","retry":$retry,"keyframes":["${keyframeDocumentIds["start"]}","${keyframeDocumentIds["mid"]}","${keyframeDocumentIds["door"]}"]}"""
        }
    }

    /** A public no-argument implementation, for the service-entry discovery. */
    class ServiceProvider : DoorScanProvider by FakeProvider(DoorScanAvailability.READY)

    // ── Discovery (contract section 1) ───────────────────────────────────────

    @Test
    fun `without the module there is no provider and the capability is photo`() = runTest {
        assertNull("the core test classpath has no sdk-ar", DoorScan.discover(javaClass.classLoader))
        assertNull(DoorScan.provider())
        assertEquals(DoorScan.Capability(DoorScan.PHOTO), DoorScan.capability(context, DoorScan.provider(), installOffered = false))
        assertFalse(DoorScan.announces(context))
    }

    @Test
    fun `a META-INF services entry for DoorScanProvider is found at runtime`() {
        val dir = createTempDir("svc")
        try {
            File(dir, "META-INF/services").mkdirs()
            File(dir, "META-INF/services/com.usesense.sdk.door.DoorScanProvider").writeText(ServiceProvider::class.java.name + "\n")
            val loader = URLClassLoader(arrayOf(dir.toURI().toURL()), javaClass.classLoader)
            val found = DoorScan.discover(loader)
            assertNotNull(found)
            assertTrue(found is ServiceProvider)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the implementation class name is the sdk-ar provider`() {
        assertEquals("com.usesense.sdk.ar.ArDoorScanProvider", DoorScanProvider.IMPLEMENTATION)
    }

    @Test
    fun `forceAbsent hides an override, and an override stands in for the module`() {
        val fake = FakeProvider(DoorScanAvailability.READY)
        DoorScan.providerOverride = fake
        assertSame(fake, DoorScan.provider())
        DoorScan.forceAbsent = true
        assertNull(DoorScan.provider())
    }

    // ── Capability (DR-5, contract section 1) ────────────────────────────────

    @Test
    fun `installed ARCore with depth is scan_depth, without depth scan`() = runTest {
        assertEquals(DoorScan.SCAN_DEPTH, DoorScan.capability(context, FakeProvider(DoorScanAvailability.READY, depth = true), false).value)
        assertEquals(DoorScan.SCAN, DoorScan.capability(context, FakeProvider(DoorScanAvailability.READY, depth = false), false).value)
        assertEquals("a depth check that fails is no depth", DoorScan.SCAN, DoorScan.capability(context, FakeProvider(DoorScanAvailability.READY, depthThrows = true), false).value)
    }

    @Test
    fun `ARCore to install is offered once, then photos`() = runTest {
        val first = DoorScan.capability(context, FakeProvider(DoorScanAvailability.NEEDS_INSTALL), installOffered = false)
        assertEquals(DoorScan.PHOTO, first.value)
        assertTrue(first.needsInstall)
        assertTrue(first.canScan)
        val again = DoorScan.capability(context, FakeProvider(DoorScanAvailability.NEEDS_INSTALL), installOffered = true)
        assertEquals(DoorScan.Capability(DoorScan.PHOTO), again)
        assertFalse(again.canScan)
    }

    @Test
    fun `UNKNOWN_CHECKING is asked again and settles within the 2 second limit`() = runTest {
        val p = FakeProvider(DoorScanAvailability.CHECKING, DoorScanAvailability.CHECKING, DoorScanAvailability.READY)
        assertEquals(DoorScan.SCAN, DoorScan.capability(context, p, false).value)
        assertEquals(3, p.asked)
    }

    @Test
    fun `still checking after 2 seconds is photos, never a wait beyond it`() = runTest {
        val p = FakeProvider(DoorScanAvailability.CHECKING)
        val started = testScheduler.currentTime
        assertEquals(DoorScan.Capability(DoorScan.PHOTO), DoorScan.capability(context, p, false))
        val waited = testScheduler.currentTime - started
        assertTrue("waited $waited ms", waited in DoorScan.CHECK_WAIT_MS..DoorScan.CHECK_WAIT_MS + 100)
    }

    @Test
    fun `unsupported or a failing check is photos`() = runTest {
        assertEquals(DoorScan.PHOTO, DoorScan.capability(context, FakeProvider(DoorScanAvailability.UNSUPPORTED), false).value)
        val throwing = object : DoorScanProvider by FakeProvider(DoorScanAvailability.READY) {
            override fun availability(context: Context): DoorScanAvailability = error("ARCore blew up")
        }
        assertEquals(DoorScan.PHOTO, DoorScan.capability(context, throwing, false).value)
    }

    @Test
    fun `door_scan_v1 is announced only with the module and a phone that can scan, next to door_photo_v1`() {
        val none = RunnerCapabilities.of(locationSupported = true, frontCamera = true, rearCamera = true, doorScan = false)
        assertTrue(DoorPhotoCapture.CAPABILITY in none)
        assertFalse(DoorScan.CAPABILITY in none)
        val scan = RunnerCapabilities.of(locationSupported = true, frontCamera = true, rearCamera = true, doorScan = true)
        assertTrue(DoorPhotoCapture.CAPABILITY in scan)
        assertTrue(DoorScan.CAPABILITY in scan)
        assertFalse("no rear camera, no scan", DoorScan.CAPABILITY in RunnerCapabilities.of(true, true, false, doorScan = true))
        assertFalse("no location, no scan", DoorScan.CAPABILITY in RunnerCapabilities.of(false, true, true, doorScan = true))

        DoorScan.providerOverride = FakeProvider(DoorScanAvailability.READY)
        assertTrue(DoorScan.announces(context, DoorScan.provider()))
        DoorScan.providerOverride = FakeProvider(DoorScanAvailability.UNSUPPORTED)
        assertFalse(DoorScan.announces(context, DoorScan.provider()))
        DoorScan.providerOverride = FakeProvider(DoorScanAvailability.CHECKING)
        assertFalse("CHECKING is not announced yet", DoorScan.announces(context, DoorScan.provider()))
    }

    @Test
    fun `out of a run the progress read announces photos always, and the scan only with a module that can scan`() {
        assertEquals(listOf("door_photo_v1"), DoorScan.progressCapabilities(context, null))
        assertEquals(listOf("door_photo_v1"), DoorScan.progressCapabilities(context, FakeProvider(DoorScanAvailability.UNSUPPORTED)))
        assertEquals(listOf("door_photo_v1", "door_scan_v1"), DoorScan.progressCapabilities(context, FakeProvider(DoorScanAvailability.READY)))
    }

    // ── The scan block (contract section 2) ──────────────────────────────────

    @Test
    fun `the scan block is read with its limits, and held to DR-8`() {
        val b = DoorScan.decodeBlock(
            JSONObject("""{"min_path_m":5,"max_path_m":150,"min_duration_s":15,"max_duration_s":120,"retries_left":2,"attestation_nonce":"an_x"}"""),
        )!!
        assertEquals(DoorScanBlock(5.0, 150.0, 15, 120, 2), b)
        assertEquals(DoorScanRequest(5.0, 150.0, 15, 120, false), b.request())
        val wild = DoorScan.decodeBlock(JSONObject("""{"min_path_m":-3,"max_path_m":900,"min_duration_s":1,"max_duration_s":999,"retries_left":7}"""))!!
        assertEquals(DoorScanBlock(0.0, 150.0, 1, 120, 2), wild)
        assertNull(DoorScan.decodeBlock(null))
    }

    @Test
    fun `the scan is offered only with a scan block, retries left and a phone that can scan`() {
        val block = DoorScanBlock(retriesLeft = 1)
        assertTrue(DoorScan.offersScan(DoorScan.Capability(DoorScan.SCAN), block))
        assertTrue(DoorScan.offersScan(DoorScan.Capability(DoorScan.PHOTO, needsInstall = true), block))
        assertFalse("no scan block: photos only", DoorScan.offersScan(DoorScan.Capability(DoorScan.SCAN_DEPTH), null))
        assertFalse("retries_left 0: photos only", DoorScan.offersScan(DoorScan.Capability(DoorScan.SCAN_DEPTH), block.copy(retriesLeft = 0)))
        assertFalse(DoorScan.offersScan(DoorScan.Capability(DoorScan.PHOTO), block))
        assertFalse(DoorScan.offersScan(null, block))
    }

    @Test
    fun `the door action carries the scan block, and a Phase 1 door action has none`() {
        fun parse(action: String): AddressAction.CaptureDoor {
            registerAddressModule()
            val pending = FlowRunView.decode(
                JSONObject("""{"flowRun":{"id":"fr","state":"in_progress","cursorStepId":"s","pendingAction":$action}}"""),
            ).pendingAction as PendingAction.Extension
            return AddressActions.decode(pending) as AddressAction.CaptureDoor
        }
        val phase1 = parse("""{"kind":"capture","capture":"door","toolId":"residency_digital","min_photos":1,"max_photos":3}""")
        assertEquals(AddressAction.CaptureDoor("residency_digital", 1, 3, null), phase1)
        val scan = parse("""{"kind":"capture","capture":"door","toolId":"residency_digital","min_photos":1,"max_photos":3,"scan":{"min_path_m":5,"max_path_m":150,"min_duration_s":15,"max_duration_s":120,"retries_left":1}}""")
        assertEquals(DoorScanBlock(5.0, 150.0, 15, 120, 1), scan.scan)
    }

    // ── S and the attestation (contract section 5) ───────────────────────────

    @Test
    fun `S is the prefix, the scan_id and the hex SHA-256 of the scan text`() {
        val text = """{"kind":"door_scan","version":1}"""
        val s = DoorScan.statement("8f14e45f-ceea-4e7a-9f3b-6b3c3f2a1d00", text)
        val hex = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        assertEquals("usesense-door-scan-v1|8f14e45f-ceea-4e7a-9f3b-6b3c3f2a1d00|$hex", s)
        // Pinned: SHA-256 of "abc".
        assertEquals("usesense-door-scan-v1|id|ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", DoorScan.statement("id", "abc"))
    }

    @Test
    fun `the signature is SHA256withECDSA over UTF-8 S, DER, base64, sent as a device_key attestation`() = runTest {
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val kp = kpg.generateKeyPair()
        val provider = FakeProvider(DoorScanAvailability.READY)
        val scan = finished()
        var signedText: String? = null
        val prepared = DoorScan.prepare(scan, provider, upload = { f -> "doc_${f.name}" }) { s ->
            signedText = s
            val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(s.toByteArray(Charsets.UTF_8)) }.sign()
            AddressDeviceKey.Signed("kid_1", Base64.getEncoder().encodeToString(sig))
        } as DoorScan.Prepared.Ready
        val inputs = prepared.inputs
        assertEquals(setOf("capability", "scan", "scan_attestation"), inputs.keys().asSequence().toSet())
        assertEquals("scan_depth", inputs.getString("capability"))
        val text = inputs.getString("scan")
        assertEquals(DoorScan.statement(scan.scanId, text), signedText)
        val att = inputs.getJSONObject("scan_attestation")
        assertEquals(setOf("kind", "key_id", "signature"), att.keys().asSequence().toSet())
        assertEquals("device_key", att.getString("kind"))
        assertEquals("kid_1", att.getString("key_id"))
        val ok = Signature.getInstance("SHA256withECDSA").apply { initVerify(kp.public); update(signedText!!.toByteArray(Charsets.UTF_8)) }
            .verify(Base64.getDecoder().decode(att.getString("signature")))
        assertTrue("the signature verifies over S", ok)
    }

    @Test
    fun `without a registered device key the scan goes without scan_attestation`() = runTest {
        val prepared = DoorScan.prepare(finished(), FakeProvider(DoorScanAvailability.READY), upload = { "doc_${it.name}" }) { null } as DoorScan.Prepared.Ready
        assertEquals(setOf("capability", "scan"), prepared.inputs.keys().asSequence().toSet())
    }

    // ── Resend after a lost response (contract section 4) ────────────────────

    @Test
    fun `a resend reuses the scan_id, the stored keyframes and the same text, and signs once`() = runTest {
        val provider = FakeProvider(DoorScanAvailability.READY)
        val scan = finished(retry = 1)
        val uploads = ArrayList<String>()
        var signs = 0
        val sign: suspend (String) -> AddressDeviceKey.Signed? = { signs++; AddressDeviceKey.Signed("k", "c2ln") }
        val first = DoorScan.prepare(scan, provider, upload = { f -> uploads += f.name; "doc_${uploads.size}" }, sign = sign) as DoorScan.Prepared.Ready
        val again = DoorScan.prepare(scan, provider, upload = { f -> uploads += f.name; "doc_${uploads.size}" }, sign = sign) as DoorScan.Prepared.Ready
        assertEquals(first.inputs.toString(), again.inputs.toString())
        assertEquals(listOf("start.jpg", "mid.jpg", "door.jpg"), uploads)
        assertEquals(1, signs)
        assertEquals(1, provider.payloadCalls.size)
        val (scanId, retry, ids) = provider.payloadCalls.single()
        assertEquals(scan.scanId, scanId)
        assertEquals(1, retry)
        assertEquals(mapOf("start" to "doc_1", "mid" to "doc_2", "door" to "doc_3"), ids)
        assertTrue("a UUID v4", Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(scanId))
    }

    @Test
    fun `a fresh scan never reuses the keyframe ids of an earlier one`() = runTest {
        val provider = FakeProvider(DoorScanAvailability.READY)
        var n = 0
        val first = finished()
        val second = finished(retry = 1)
        DoorScan.prepare(first, provider, upload = { "doc_${++n}" }) { null }
        DoorScan.prepare(second, provider, upload = { "doc_${++n}" }) { null }
        assertEquals(6, n)
        assertTrue(first.documentIds.values.intersect(second.documentIds.values.toSet()).isEmpty())
        val (_, _, ids) = provider.payloadCalls.last()
        assertEquals(mapOf("start" to "doc_4", "mid" to "doc_5", "door" to "doc_6"), ids)
    }

    @Test
    fun `keyframes are uploaded right after the scan, never long after it`() = runTest {
        val provider = FakeProvider(DoorScanAvailability.READY)
        val ended = 1_000_000L
        val scan = DoorScan.Finished(DoorScan.SCAN, finished().recording, finished().keyframes, 0, finishedAtMs = ended)
        var uploads = 0
        // Within the window: uploaded.
        val ok = DoorScan.prepare(scan, provider, upload = { if (++uploads == 2) null else "doc_$uploads" }, nowMs = { ended + 60_000L }) { null }
        assertTrue(ok is DoorScan.Prepared.Failed && ok.retryable)
        // Too long after the scan (the server refuses a keyframe uploaded 10 minutes after the end): not uploaded.
        val late = DoorScan.prepare(scan, provider, upload = { ++uploads; "doc_$uploads" }, nowMs = { ended + DoorScan.KEYFRAME_UPLOAD_LIMIT_MS + 1 }) { null }
        assertTrue(late is DoorScan.Prepared.Failed && !late.retryable && late.late)
        assertEquals(2, uploads)
        assertTrue(DoorScan.KEYFRAME_UPLOAD_LIMIT_MS < 10 * 60_000L)
        // With every keyframe already stored, a late resend (a lost response) is the same answer.
        val all = DoorScan.Finished(DoorScan.SCAN, scan.recording, scan.keyframes, 0, finishedAtMs = ended)
        DoorScan.prepare(all, provider, upload = { "doc_x" }, nowMs = { ended }) { null }
        val resend = DoorScan.prepare(all, provider, upload = { throw AssertionError("no upload") }, nowMs = { ended + 3_600_000L }) { null }
        assertTrue(resend is DoorScan.Prepared.Ready)
    }

    @Test
    fun `a fresh scan gets a fresh scan_id`() {
        assertFalse(finished().scanId == finished().scanId)
    }

    @Test
    fun `a keyframe that could not be stored keeps the others and can be sent again`() = runTest {
        val scan = finished()
        var n = 0
        val failed = DoorScan.prepare(scan, FakeProvider(DoorScanAvailability.READY), upload = { if (++n == 2) null else "doc_$n" }) { null }
        assertTrue(failed is DoorScan.Prepared.Failed && failed.retryable)
        assertEquals(mapOf("start" to "doc_1"), HashMap(scan.documentIds))
        val ok = DoorScan.prepare(scan, FakeProvider(DoorScanAvailability.READY), upload = { "doc_${++n}" }) { null }
        assertTrue(ok is DoorScan.Prepared.Ready)
        assertEquals(setOf("start", "mid", "door"), scan.documentIds.keys)
    }

    @Test
    fun `a payload over 512 KiB is not sent (photos)`() = runTest {
        val big = object : DoorScanProvider by FakeProvider(DoorScanAvailability.READY) {
            override fun payload(recording: File, scanId: String, retry: Int, keyframeDocumentIds: Map<String, String>) = "x".repeat(512 * 1024 + 1)
        }
        val r = DoorScan.prepare(finished(), big, upload = { "d" }) { null }
        assertTrue(r is DoorScan.Prepared.Failed && !r.retryable)
    }

    @Test
    fun `the retry field counts earlier rescans, held to 0 to 2`() {
        assertEquals(0, DoorScan.retryOf(0))
        assertEquals(2, DoorScan.retryOf(5))
        assertEquals(0, DoorScan.retryOf(-1))
    }

    // ── The answer (contract section 4) ──────────────────────────────────────

    private fun answer(json: String) = DoorScan.decodeAdvance(JSONObject(json))!!

    @Test
    fun `accepted moves on, with the saved wording`() {
        val a = answer("""{"door":{"outcome":"accepted","checks":{"depth_parallax":"pass","at_place":"pass","ground_plane":"pass","frontage_vision":"not_checked"},"message_key":null,"rescan_allowed":false,"retries_left":1}}""")
        assertTrue(a.movesOn)
        assertFalse(a.canScanAgain)
        assertFalse(a.photosNext)
        assertEquals("not_checked", a.checks["frontage_vision"])
        assertEquals(DoorScan.ACCEPTED_TEXT, DoorScan.answerText(a))
    }

    @Test
    fun `rescan with retries left offers another scan or photos, with none photos`() {
        val again = answer("""{"door":{"outcome":"rescan","checks":{"tracking_quality":"fail"},"message_key":"door.scan_retry.tracking_quality","rescan_allowed":true,"retries_left":1}}""")
        assertTrue(again.canScanAgain)
        assertFalse(again.photosNext)
        assertTrue(DoorScan.answerText(again).contains("Walk more slowly"))
        val last = answer("""{"door":{"outcome":"rescan","checks":{},"rescan_allowed":false,"retries_left":0}}""")
        assertFalse(last.canScanAgain)
        assertTrue(last.photosNext)
    }

    @Test
    fun `another scan is offered only when the answer says rescan_allowed true`() {
        // retries_left alone does not offer one: the flag decides (contract section 4).
        val noFlag = answer("""{"door":{"outcome":"rescan","checks":{},"retries_left":1}}""")
        assertFalse(noFlag.canScanAgain)
        assertTrue(noFlag.photosNext)
        val allowed = answer("""{"door":{"outcome":"rescan","checks":{},"rescan_allowed":true,"retries_left":0}}""")
        assertTrue(allowed.canScanAgain)
        assertFalse(allowed.photosNext)
        val refused = answer("""{"door":{"outcome":"rescan","checks":{},"rescan_allowed":false,"retries_left":2}}""")
        assertFalse(refused.canScanAgain)
        assertTrue(refused.photosNext)
    }

    @Test
    fun `replay_suspected moves the step on, with neutral words`() {
        val a = answer("""{"door":{"outcome":"replay_suspected","checks":{"scale":"fail"},"rescan_allowed":false,"retries_left":0}}""")
        assertTrue(a.movesOn)
        assertFalse(a.photosNext)
        assertFalse(DoorScan.answerText(a).contains("replay", ignoreCase = true))
    }

    @Test
    fun `photos_only goes to photos`() {
        val a = answer("""{"door":{"outcome":"photos_only","checks":{},"rescan_allowed":false,"retries_left":0}}""")
        assertTrue(a.photosNext)
        assertFalse(a.canScanAgain)
    }

    @Test
    fun `no door object is no answer, and the out-of-run body is read the same way`() {
        assertNull(DoorScan.decodeAdvance(JSONObject("""{"flowRun":{}}""")))
        assertEquals(DoorScan.OUTCOME_ACCEPTED, DoorScan.decodeAnswer(JSONObject("""{"outcome":"accepted","checks":{},"rescan_allowed":false,"retries_left":0}"""))!!.outcome)
    }

    @Test
    fun `409 scan_not_offered falls back to photos`() {
        assertTrue(DoorScan.isScanNotOffered(FlowsClient.translate(409, "scan_not_offered", "no")))
        assertFalse(DoorScan.isScanNotOffered(FlowsClient.translate(409, "door_not_pending", "no")))
    }

    @Test
    fun `no scan copy says or implies blurring or anonymising (contract section 3)`() {
        val words = Regex("blur|anonym|mask|pixelat", RegexOption.IGNORE_CASE)
        val all = DoorScan.INTRO_TEXT + listOf("accepted", "rescan", "replay_suspected", "photos_only").map {
            DoorScan.answerText(DoorScan.Answer(it, emptyMap(), null, it == "rescan", if (it == "rescan") 1 else 0))
        } + listOf("limits", "install", "unavailable").mapNotNull { DoorScan.fallbackText(it) } +
            MESSAGE_KEYS.map { DoorScan.messageText(it)!! }
        all.forEach { assertFalse(it, words.containsMatchIn(it)) }
    }

    private val MESSAGE_KEYS = listOf(
        "door.scan_accepted", "door.scan_received", "door.scan_retry.limits", "door.scan_photos_only", "door.photos_received",
        "door.camera_unavailable", "door.scan_retry.tracking_quality", "door.scan_retry.ground_plane", "door.scan_retry.door_plane",
        "door.scan_retry.at_place", "door.scan_retry.depth_parallax", "door.scan_retry.scale", "door.scan_retry.heading",
        "door.scan_retry.frontage_vision",
    )

    @Test
    fun `every message key the server sends has its own wording, and an unknown key a generic line`() {
        val texts = MESSAGE_KEYS.map { DoorScan.messageText(it) }
        texts.forEach { assertNotNull(it) }
        assertEquals("each check has its own words", MESSAGE_KEYS.size, texts.toSet().size)
        assertNotNull("a check this SDK does not know still reads as a retry", DoorScan.messageText("door.scan_retry.new_check"))
        assertNull(DoorScan.messageText("door.something_new"))
        val unknown = DoorScan.Answer("accepted", emptyMap(), "door.something_new", false, 0)
        assertEquals(DoorScan.GENERIC_TEXT, DoorScan.answerText(unknown))
        assertEquals(DoorScan.RECEIVED_TEXT, DoorScan.answerText(DoorScan.Answer("replay_suspected", emptyMap(), "door.scan_received", false, 0)))
    }

    @Test
    fun `retries_left is never above 2 (min of 2 and 3 minus the scans made)`() {
        assertEquals(2, DoorScan.decodeAnswer(JSONObject("""{"outcome":"rescan","retries_left":3,"rescan_allowed":true}"""))!!.retriesLeft)
        assertEquals(0, DoorScan.decodeAnswer(JSONObject("""{"outcome":"rescan","retries_left":-1}"""))!!.retriesLeft)
    }

    @Test
    fun `the scan answer inputs are exactly capability and scan, plus scan_attestation when signed`() {
        assertEquals("""{"capability":"scan","scan":"{}"}""", DoorScan.inputs("scan", "{}").toString())
    }

    private fun finished(retry: Int = 0): DoorScan.Finished {
        val dir = createTempDir("scan")
        val rec = File(dir, "recording.json").apply { writeText("{}") }
        val kf = listOf("start", "mid", "door").associateWith { File(dir, "$it.jpg").apply { writeBytes(byteArrayOf(1)) } }
        return DoorScan.Finished(DoorScan.SCAN_DEPTH, rec, kf, retry)
    }
}
