package com.usesense.sdk.flows

import android.content.Context
import com.usesense.sdk.door.DoorScanAvailability
import com.usesense.sdk.door.DoorScanProvider
import com.usesense.sdk.door.DoorScanRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.util.ServiceLoader
import java.util.UUID

/**
 * The door scan in the core SDK (Human at Address Phase 2b,
 * haa-phase2b-contract.md). The AR session itself lives in the optional
 * module `ai.usesense:sdk-ar`; the core only finds it, decides the
 * capability, uploads the keyframes, signs and sends the answer, and reads
 * the server's `door` answer. With no module everything here reports
 * `photo` and the Phase 1 photo step is unchanged.
 */
internal object DoorScan {
    /** Announced only when the module is present and the phone can scan (contract section 1). */
    const val CAPABILITY = "door_scan_v1"

    const val SCAN_DEPTH = "scan_depth"
    const val SCAN = "scan"
    const val PHOTO = "photo"

    /** The scan intro's copy version for the `address.door_capture` grant (the photo copy stays `door_capture.v2`). */
    const val COPY_VERSION = "door_capture.scan.v1"

    /** Each keyframe is a frontage document with this captureMethod (contract section 3). */
    const val KEYFRAME_CAPTURE_METHOD = "scan_keyframe"

    /** Contract section 1: never wait longer than this for ARCore's answer. */
    const val CHECK_WAIT_MS = 2_000L
    private const val CHECK_POLL_MS = 100L

    /** Contract section 4: the payload text is at most 512 KiB. */
    const val MAX_PAYLOAD_BYTES = 512 * 1024

    /**
     * Keyframes are uploaded during or right after the scan: the server
     * refuses one uploaded more than 10 minutes after the scan's end. The
     * client stops a minute inside that.
     */
    const val KEYFRAME_UPLOAD_LIMIT_MS = 9 * 60_000L

    /** What the person reads when a scan's keyframes could not be sent in time. */
    const val LATE_TEXT = "The scan could not be sent in time, so it was not kept. Please scan again, or take photos instead."

    /** DR-8: one scan plus at most 2 retries. */
    const val MAX_RETRY = 2

    // ── Discovery ────────────────────────────────────────────────────────────

    @Volatile private var found: Any? = null

    /** Tests set this to stand in for (or, with [NONE], hide) the module. */
    @Volatile internal var providerOverride: DoorScanProvider? = null
    @Volatile internal var forceAbsent: Boolean = false

    /**
     * The `sdk-ar` implementation, or null without the module. A service
     * entry first, then the known class name; looked up once.
     */
    @JvmStatic
    fun provider(): DoorScanProvider? {
        if (forceAbsent) return null
        providerOverride?.let { return it }
        val cached = found
        if (cached != null) return cached as? DoorScanProvider
        val p = discover(DoorScanProvider::class.java.classLoader)
        found = p ?: NONE
        return p
    }

    private val NONE = Any()

    /** Finds the implementation through [loader]; null when the module is absent. Never throws. */
    @JvmStatic
    internal fun discover(loader: ClassLoader?): DoorScanProvider? {
        runCatching {
            ServiceLoader.load(DoorScanProvider::class.java, loader).iterator().let { if (it.hasNext()) return it.next() }
        }
        return runCatching {
            Class.forName(DoorScanProvider.IMPLEMENTATION, true, loader).getDeclaredConstructor().newInstance() as? DoorScanProvider
        }.getOrNull()
    }

    // ── Capability (contract section 1, DR-5) ────────────────────────────────

    /** The capability at prompt time, and whether the scan first needs ARCore installed. */
    data class Capability(val value: String, val needsInstall: Boolean = false) {
        val canScan: Boolean get() = value == SCAN || value == SCAN_DEPTH || needsInstall
    }

    /**
     * ARCore's availability, asked again every 100 ms while it is
     * `CHECKING`, for at most [waitMs] (then photos). Never throws.
     */
    suspend fun availability(context: Context, provider: DoorScanProvider, waitMs: Long = CHECK_WAIT_MS): DoorScanAvailability {
        var waited = 0L
        while (true) {
            val a = try {
                provider.availability(context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                DoorScanAvailability.UNSUPPORTED
            }
            if (a != DoorScanAvailability.CHECKING) return a
            if (waited >= waitMs) return DoorScanAvailability.UNSUPPORTED
            delay(CHECK_POLL_MS)
            waited += CHECK_POLL_MS
        }
    }

    /**
     * The capability at prompt time (DR-5): `photo` without the module or an
     * AR-capable phone; `scan_depth` when ARCore is installed and supports
     * depth; `scan` without depth; and an install offer (value `photo`,
     * [Capability.needsInstall]) when ARCore must be installed and the offer
     * has not been made before ([installOffered]). Run off the main thread.
     */
    suspend fun capability(context: Context, provider: DoorScanProvider?, installOffered: Boolean, waitMs: Long = CHECK_WAIT_MS): Capability {
        if (provider == null) return Capability(PHOTO)
        return when (availability(context, provider, waitMs)) {
            DoorScanAvailability.READY -> {
                val depth = try {
                    provider.supportsDepth(context)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
                Capability(if (depth) SCAN_DEPTH else SCAN)
            }
            DoorScanAvailability.NEEDS_INSTALL -> Capability(PHOTO, needsInstall = !installOffered)
            else -> Capability(PHOTO)
        }
    }

    /**
     * Whether to announce [CAPABILITY] (contract section 1): the module is
     * present and the phone can scan, now or after the one install offer.
     * Non-blocking; `CHECKING` does not announce (the runner asks again
     * shortly, [announceLater]).
     */
    @JvmStatic
    fun announces(context: Context, provider: DoorScanProvider? = provider()): Boolean {
        if (provider == null) return false
        val a = runCatching { provider.availability(context) }.getOrDefault(DoorScanAvailability.UNSUPPORTED)
        return a == DoorScanAvailability.READY || (a == DoorScanAvailability.NEEDS_INSTALL && !installOffered(context))
    }

    /** As [announces], waiting out `CHECKING` for at most [waitMs]. */
    suspend fun announceLater(context: Context, provider: DoorScanProvider? = provider(), waitMs: Long = CHECK_WAIT_MS): Boolean {
        if (provider == null) return false
        val a = availability(context, provider, waitMs)
        return a == DoorScanAvailability.READY || (a == DoorScanAvailability.NEEDS_INSTALL && !installOffered(context))
    }

    /**
     * Whether the door step offers the scan: the action carries a `scan`
     * block with `retries_left` above 0 (contract section 2) and the phone
     * can scan. Otherwise photos only.
     */
    @JvmStatic
    fun offersScan(capability: Capability?, block: DoorScanBlock?): Boolean =
        block != null && block.retriesLeft > 0 && capability != null && capability.canScan

    // ── What the phone keeps (DR-5) ──────────────────────────────────────────

    private const val PREFS = "usesense_door_scan"
    private const val KEY_CAPABILITY = "capability"
    private const val KEY_INSTALL_OFFERED = "install_offered"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The capability last decided at a door prompt, stored with the device (DR-5). */
    @JvmStatic
    fun storedCapability(context: Context): String? = runCatching { prefs(context).getString(KEY_CAPABILITY, null) }.getOrNull()

    @JvmStatic
    fun storeCapability(context: Context, value: String) {
        runCatching { prefs(context).edit().putString(KEY_CAPABILITY, value).apply() }
    }

    /** The install offer is made once (contract section 1). */
    @JvmStatic
    fun installOffered(context: Context): Boolean = runCatching { prefs(context).getBoolean(KEY_INSTALL_OFFERED, false) }.getOrDefault(false)

    @JvmStatic
    fun markInstallOffered(context: Context) {
        runCatching { prefs(context).edit().putBoolean(KEY_INSTALL_OFFERED, true).apply() }
    }

    /**
     * The door capabilities announced on the progress read out of a run
     * (contract section 6): `door_photo_v1` always (every client offers
     * photos out of a run), `door_scan_v1` when the module can scan.
     */
    @JvmStatic
    fun progressCapabilities(context: Context, provider: DoorScanProvider? = provider()): List<String> =
        listOf(DoorPhotoCapture.CAPABILITY) + if (announces(context, provider)) listOf(CAPABILITY) else emptyList()

    // ── Scans already sent, for `retry` (contract section 6) ─────────────────

    private const val KEY_SENT = "sent:"

    /** How many scans this phone already sent for [claim] (a run or a window), 0 to 2. */
    @JvmStatic
    fun scansSent(context: Context, claim: String): Int =
        runCatching { prefs(context).getInt(KEY_SENT + claim, 0) }.getOrDefault(0).coerceIn(0, MAX_RETRY)

    /** Counts a scan the server answered; a resend of the same scan_id is not counted again. */
    @JvmStatic
    fun markSent(context: Context, claim: String, scanId: String) {
        runCatching {
            val p = prefs(context)
            if (p.getString(KEY_SENT + claim + ":last", null) == scanId) return
            p.edit().putInt(KEY_SENT + claim, p.getInt(KEY_SENT + claim, 0) + 1).putString(KEY_SENT + claim + ":last", scanId).apply()
        }
    }

    // ── The action's scan block (contract section 2) ─────────────────────────

    /**
     * The action's `scan` object, or null when it is absent. Limits outside
     * DR-8 are held to it; `retries_left` to 0..2 as the contract writes it.
     */
    @JvmStatic
    fun decodeBlock(o: JSONObject?): DoorScanBlock? {
        if (o == null) return null
        val minPath = o.optDouble("min_path_m", 5.0).takeIf { it.isFinite() } ?: 5.0
        val maxPath = o.optDouble("max_path_m", 150.0).takeIf { it.isFinite() } ?: 150.0
        val minDur = o.optInt("min_duration_s", 15)
        val maxDur = o.optInt("max_duration_s", 120)
        val lo = minPath.coerceIn(0.0, 150.0)
        val loDur = minDur.coerceIn(0, 120)
        return DoorScanBlock(
            minPathM = lo,
            maxPathM = maxPath.coerceIn(lo, 150.0),
            minDurationS = loDur,
            maxDurationS = maxDur.coerceIn(loDur, 120),
            retriesLeft = o.optInt("retries_left", 0).coerceIn(0, MAX_RETRY),
        )
    }

    // ── The answer (contract sections 4 and 5) ───────────────────────────────

    /** A fresh `scan_id` per scan (UUID v4). */
    @JvmStatic
    fun newScanId(): String = UUID.randomUUID().toString()

    /** `S = "usesense-door-scan-v1|" + scan_id + "|" + hex(SHA-256(UTF-8 scan text))`. */
    @JvmStatic
    fun statement(scanId: String, scanText: String): String =
        "usesense-door-scan-v1|$scanId|${CheckInAttestation.sha256Hex(scanText)}"

    /** `{kind: "device_key", key_id, signature}`: SHA256withECDSA over UTF-8 S with the Phase 1 device key. */
    @JvmStatic
    fun attestation(signed: com.usesense.sdk.address.AddressDeviceKey.Signed): JSONObject =
        JSONObject().put("kind", "device_key").put("key_id", signed.keyId).put("signature", signed.signature)

    /** The scan answer, exactly `{capability, scan, scan_attestation?}`. */
    @JvmStatic
    @JvmOverloads
    fun inputs(capability: String, scanText: String, attestation: JSONObject? = null): JSONObject =
        JSONObject().put("capability", capability).put("scan", scanText).apply { attestation?.let { put("scan_attestation", it) } }

    /** What the server said about a scan: `door: {outcome, checks, message_key, rescan_allowed, retries_left}`. */
    data class Answer(
        val outcome: String,
        val checks: Map<String, String>,
        val messageKey: String?,
        val rescanAllowed: Boolean,
        val retriesLeft: Int,
    ) {
        /** Another scan may be taken: only when the server says `rescan_allowed: true` (true only on `rescan`). */
        val canScanAgain: Boolean get() = outcome == OUTCOME_RESCAN && rescanAllowed

        /** Photos are the way on: `photos_only`, or a `rescan` with no retry left. */
        val photosNext: Boolean get() = outcome == OUTCOME_PHOTOS_ONLY || (outcome == OUTCOME_RESCAN && !canScanAgain)

        /** The step is over for the scan: `accepted` or `replay_suspected` (the step moves on). */
        val movesOn: Boolean get() = outcome == OUTCOME_ACCEPTED || outcome == OUTCOME_REPLAY_SUSPECTED
    }

    const val OUTCOME_ACCEPTED = "accepted"
    const val OUTCOME_RESCAN = "rescan"
    const val OUTCOME_REPLAY_SUSPECTED = "replay_suspected"
    const val OUTCOME_PHOTOS_ONLY = "photos_only"

    /** The `door` object of an advance response (or the out-of-run 200 body itself); null with no outcome. */
    @JvmStatic
    fun decodeAnswer(door: JSONObject?): Answer? {
        val outcome = door?.optString("outcome", "")?.takeIf { it.isNotEmpty() } ?: return null
        val checks = LinkedHashMap<String, String>()
        door.optJSONObject("checks")?.let { c -> c.keys().forEach { k -> checks[k] = c.optString(k, "") } }
        // Contract section 2: min(2, 3 minus the scans made), so never above 2.
        val retries = door.optInt("retries_left", 0).coerceIn(0, MAX_RETRY)
        return Answer(
            outcome = outcome,
            checks = checks,
            messageKey = door.optString("message_key", "").takeIf { it.isNotEmpty() && !door.isNull("message_key") },
            // Only the server's own flag offers another scan; absent is false.
            rescanAllowed = door.optBoolean("rescan_allowed", false),
            retriesLeft = retries,
        )
    }

    /** In a run: the `door` object at the top level of the advance response. */
    @JvmStatic
    fun decodeAdvance(response: JSONObject?): Answer? = decodeAnswer(response?.optJSONObject("door"))

    /** True when the server refused the scan because it was not offered (DR-7): fall back to photos. */
    @JvmStatic
    fun isScanNotOffered(e: FlowError): Boolean = e.serverCode == "scan_not_offered"

    /**
     * What the person reads after a scan answer: the wording for the
     * server's message_key (contract section 8), a generic line for a key
     * this SDK does not know, and the outcome when there is no key. Never
     * says or implies that images are blurred (contract section 3).
     */
    @JvmStatic
    fun answerText(a: Answer): String = a.messageKey?.let { messageText(it) ?: GENERIC_TEXT } ?: when (a.outcome) {
        OUTCOME_ACCEPTED -> ACCEPTED_TEXT
        OUTCOME_REPLAY_SUSPECTED -> RECEIVED_TEXT
        OUTCOME_PHOTOS_ONLY -> PHOTOS_ONLY_TEXT
        else -> if (a.canScanAgain) "We could not use this scan. Please scan again, or take photos instead." else PHOTOS_ONLY_TEXT
    }

    /** The English wording for each door message key the server sends; null for a key not listed here. */
    @JvmStatic
    fun messageText(key: String): String? = when (key) {
        "door.scan_accepted" -> ACCEPTED_TEXT
        // Replay suspected: deliberately neutral (contract section 8).
        "door.scan_received" -> RECEIVED_TEXT
        "door.scan_photos_only" -> PHOTOS_ONLY_TEXT
        "door.photos_received" -> "Thanks. We have your photos of the front."
        "door.camera_unavailable" -> "Thanks. We noted that the camera could not be used."
        in VisionCheck.KEYS -> VisionCheck.messageText(key)
        "door.scan_retry.limits" -> "The scan was too short or too long. Please scan again from the street or gate, or take photos instead."
        else -> if (key.startsWith(RETRY_PREFIX)) retryText(key.removePrefix(RETRY_PREFIX)) else null
    }

    private const val RETRY_PREFIX = "door.scan_retry."

    /** `door.scan_retry.<check>`: what to do differently, by the check that failed (spec 9.5). */
    private fun retryText(check: String): String = when (check) {
        "tracking_quality" -> "The camera lost its place during the scan. Walk more slowly with the camera pointed ahead, in good light."
        "ground_plane" -> "We could not see the ground during the scan. Hold the phone at chest height and point it ahead as you walk."
        "door_plane" -> "We could not find the door or wall where you tapped. Stand facing the door, a step or two away, and tap again."
        "at_place" -> "Your location during the scan did not match the address. Scan again at the address, or take photos instead."
        "depth_parallax" -> "The scan did not show enough of the way to the door. Start further back and walk to the door."
        "scale" -> "The scan did not match your location readings. Scan again outside with location on, or take photos instead."
        "heading" -> "The direction of the scan did not match your location readings. Keep the phone away from metal and scan again, or take photos instead."
        "frontage_vision" -> "The door photo did not clearly show the front of the place. Scan again and finish facing the door."
        else -> "We could not use this scan. Please scan again, or take photos instead."
    }

    const val GENERIC_TEXT = "Thanks. We have your answer."
    const val RECEIVED_TEXT = "Thanks. We have your scan."
    const val PHOTOS_ONLY_TEXT = "We could not use the scan. Please take photos of the front instead."

    const val ACCEPTED_TEXT = "Thanks. Your scan of the way to your door is saved."

    /** Why the scan screen came back without a scan, in words for the photo screen. */
    @JvmStatic
    fun fallbackText(reason: String?): String? = when (reason) {
        com.usesense.sdk.door.DoorScanResult.FALLBACK_LIMITS ->
            "The scan was too short or too long, so it was not kept. Please take photos of the front instead."
        com.usesense.sdk.door.DoorScanResult.FALLBACK_INSTALL ->
            "The download did not finish. Please take photos of the front instead."
        com.usesense.sdk.door.DoorScanResult.FALLBACK_UNAVAILABLE ->
            "The scan could not run on this phone. Please take photos of the front instead."
        com.usesense.sdk.door.DoorScanResult.FALLBACK_LOST,
        com.usesense.sdk.door.DoorScanResult.FALLBACK_PHOTOS -> null
        else -> null
    }

    /** The `retry` field: the scans this phone already sent for the claim, held to 0..2 (contract section 6). */
    @JvmStatic
    fun retryOf(rescans: Int): Int = rescans.coerceIn(0, MAX_RETRY)

    /**
     * The words on the scan intro (spec 9.3, Intro): three steps. Like the
     * photo copy, nothing here says the images are blurred or anonymised.
     */
    val INTRO_TEXT: List<String> = listOf(
        "1. Start at the street or gate.",
        "2. Walk slowly to your door with the camera pointed ahead.",
        "3. Three photos are taken on the way and kept to check the address. Avoid people and number plates where you can.",
        "We also read your location, compass and air pressure during the scan. No video leaves your phone.",
        "Next, your phone may ask to use the camera and your location.",
    )

    // ── A finished scan, ready to send (and to send again) ───────────────────

    /**
     * A scan the scan screen handed back. Its [scanId] is fixed for it, and
     * the keyframes' document ids and the payload text are kept once made,
     * so a resend after a lost response is the same answer (contract
     * section 4).
     */
    class Finished(
        val capability: String,
        val recording: File,
        /** `start`, `mid`, `door` to the JPEG files. */
        val keyframes: Map<String, File>,
        val retry: Int,
        val scanId: String = newScanId(),
        /** When the scan screen handed it back (wall clock): the keyframes are uploaded right after it. */
        val finishedAtMs: Long = System.currentTimeMillis(),
    ) {
        val documentIds = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var text: String? = null
        @Volatile var attestation: JSONObject? = null
        @Volatile var signed: Boolean = false

        /** Deletes the files on the device (DR-9: nothing kept once it is sent or given up). */
        fun discard() {
            runCatching { recording.delete() }
            keyframes.values.forEach { runCatching { it.delete() } }
        }

        companion object {
            val ROLES = listOf("start", "mid", "door")

            /** From the scan screen's `RESULT_OK` intent; null when anything is missing. */
            @JvmStatic
            fun from(data: android.content.Intent?, retry: Int): Finished? {
                if (data == null) return null
                val rec = data.getStringExtra(com.usesense.sdk.door.DoorScanResult.EXTRA_RECORDING)?.let(::File) ?: return null
                val cap = data.getStringExtra(com.usesense.sdk.door.DoorScanResult.EXTRA_CAPABILITY)?.takeIf { it == SCAN || it == SCAN_DEPTH } ?: return null
                val kf = mapOf(
                    "start" to data.getStringExtra(com.usesense.sdk.door.DoorScanResult.EXTRA_KEYFRAME_START),
                    "mid" to data.getStringExtra(com.usesense.sdk.door.DoorScanResult.EXTRA_KEYFRAME_MID),
                    "door" to data.getStringExtra(com.usesense.sdk.door.DoorScanResult.EXTRA_KEYFRAME_DOOR),
                ).mapValues { (_, p) -> p?.let(::File) ?: return null }
                if (!rec.isFile || kf.values.any { !it.isFile }) return null
                return Finished(cap, rec, kf, retryOf(retry))
            }
        }
    }

    /**
     * Uploads what is not stored yet ([upload]: a keyframe file to its
     * document id, null on failure), builds the payload text once, signs S
     * once ([sign]: null without a registered key) and returns the inputs.
     * Null when a keyframe could not be stored (try again later; nothing
     * else is lost) or the payload cannot be built or is too large (photos).
     */
    suspend fun prepare(
        scan: Finished,
        provider: DoorScanProvider,
        upload: suspend (File) -> String?,
        nowMs: () -> Long = System::currentTimeMillis,
        sign: suspend (String) -> com.usesense.sdk.address.AddressDeviceKey.Signed?,
    ): Prepared {
        for (role in Finished.ROLES) {
            if (scan.documentIds[role] != null) continue
            // The server refuses a keyframe uploaded long after its scan ended: a scan whose
            // keyframes were not stored in time is not sent (a fresh scan or photos instead).
            if (nowMs() - scan.finishedAtMs > KEYFRAME_UPLOAD_LIMIT_MS) return Prepared.Failed(retryable = false, late = true)
            val file = scan.keyframes[role] ?: return Prepared.Failed(false)
            val id = try {
                upload(file)
            } catch (e: KeyframeRefused) {
                // The vision check refused it: retake (422) or try later (503); never a failed step.
                return Prepared.Refused(e.refusal)
            } ?: return Prepared.Failed(retryable = true)
            scan.documentIds[role] = id
        }
        val text = scan.text ?: try {
            provider.payload(scan.recording, scan.scanId, scan.retry, HashMap(scan.documentIds))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return Prepared.Failed(false)
        }.also { scan.text = it }
        if (text.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) return Prepared.Failed(false)
        if (!scan.signed) {
            scan.attestation = try {
                sign(statement(scan.scanId, text))?.let(::attestation)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            scan.signed = true
        }
        return Prepared.Ready(inputs(scan.capability, text, scan.attestation))
    }

    sealed class Prepared {
        class Ready(val inputs: JSONObject) : Prepared()

        /**
         * [retryable]: a keyframe upload failed (the connection); [late]: the
         * keyframes could not be stored soon enough after the scan, so it must
         * be taken again; otherwise fall back to photos.
         */
        class Failed(val retryable: Boolean, val late: Boolean = false) : Prepared()

        /**
         * A keyframe refused by the vision check (vision contract section 4):
         * an image refusal asks for a new scan (or photos); an outage keeps
         * the scan for "Send again" later.
         */
        class Refused(val refusal: VisionCheck.Refusal) : Prepared()
    }
}

/**
 * The door action's optional `scan` block (Phase 2b contract section 2): the
 * limits the scan runs within (DR-8) and how many scans the server will
 * still accept. Sent only to a client that announced `door_scan_v1`.
 */
data class DoorScanBlock(
    val minPathM: Double = 5.0,
    val maxPathM: Double = 150.0,
    val minDurationS: Int = 15,
    val maxDurationS: Int = 120,
    val retriesLeft: Int = 0,
) {
    fun request(install: Boolean = false): DoorScanRequest = DoorScanRequest(minPathM, maxPathM, minDurationS, maxDurationS, install)

    companion object {
        /** The DR-8 limits, for a door capture out of a run (no action carries them there). */
        @JvmField
        val DEFAULT = DoorScanBlock(retriesLeft = 2)
    }
}
