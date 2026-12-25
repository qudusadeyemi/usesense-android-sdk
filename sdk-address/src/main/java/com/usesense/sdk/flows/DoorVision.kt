package com.usesense.sdk.flows

import com.usesense.sdk.address.AddressCopy
import org.json.JSONObject

/**
 * What the address vision check said about one stored frontage photo or
 * scan keyframe (vision contract section 4): the upload answer's
 * `vision: {class, confidence, blurred: true, faces, plates, signboard?}`.
 * Present only for an image that went through the check; absent when the
 * check is off. Decoding never throws.
 */
internal data class DoorVision(
    val cls: String,
    val confidence: Double,
    /** True only when the server says this image was blurred; never assumed. */
    val blurred: Boolean,
    val faces: Int,
    val plates: Int,
    val signboard: String?,
    val doorNumber: String?,
) {
    companion object {
        val CLASSES = setOf("dwelling_front", "shop_front", "gate", "street", "interior", "screen", "other")

        @JvmStatic
        fun decode(o: JSONObject?): DoorVision? {
            if (o == null) return null
            val cls = o.optString("class", "").takeIf { it.isNotEmpty() } ?: return null
            fun str(k: String) = if (!o.has(k) || o.isNull(k)) null else o.optString(k, "").trim().takeIf { it.isNotEmpty() }
            return DoorVision(
                cls = cls,
                confidence = o.optDouble("confidence", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                // Only a literal true: anything else never lets the screen say the image was blurred.
                blurred = o.opt("blurred") == true,
                faces = o.optInt("faces", 0),
                plates = o.optInt("plates", 0),
                signboard = str("signboard"),
                doorNumber = str("door_number"),
            )
        }
    }
}

/** The vision check's refusals of an upload (vision contract sections 3 and 4) and what the screens say. */
internal object VisionCheck {
    const val BLUR_FAILED = "not_checked:frontage_blur"
    const val INTERIOR = "interior_image"
    const val UNAVAILABLE = "vision_unavailable"

    /**
     * [retake]: the image was not kept and another must be taken (422);
     * otherwise the check could not run now (503): keep the image and try
     * again later, never a failure of the step.
     */
    enum class Refusal(val messageKey: String, val retake: Boolean) {
        BLUR_FAILED("door.retake.blur_failed", true),
        INTERIOR("door.retake.interior", true),
        UNAVAILABLE("door.vision_unavailable", false),
    }

    @JvmStatic
    fun refusalOf(e: Throwable?): Refusal? = when ((e as? FlowError)?.serverCode) {
        BLUR_FAILED -> Refusal.BLUR_FAILED
        INTERIOR -> Refusal.INTERIOR
        UNAVAILABLE -> Refusal.UNAVAILABLE
        else -> null
    }

    @JvmStatic
    @JvmOverloads
    fun text(r: Refusal, copy: AddressCopy = AddressCopy.current()): String = copy.t(r.messageKey)

    /** The door message keys the vision check adds (outcome `retake` among them); null for any other key. */
    @JvmStatic
    @JvmOverloads
    fun messageText(key: String, copy: AddressCopy = AddressCopy.current()): String? =
        if (key in KEYS) copy.t(key) else null

    val KEYS = setOf("door.retake.blur_failed", "door.retake.interior", "door.vision_unavailable", "door.retake.shop_front")

    /**
     * DR-16: what the check saw, in plain words, for the photos sent: the
     * class of the last one, a door number and a signboard when read, and
     * "faces and number plates blurred" only when every image says
     * `blurred: true`. Empty when no image went through the check (then
     * nothing is said about the check, and nothing about blurring).
     */
    @JvmStatic
    @JvmOverloads
    fun seenLines(visions: List<DoorVision>, copy: AddressCopy = AddressCopy.current()): List<String> {
        val last = visions.lastOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        val what = if (last.cls in DoorVision.CLASSES) copy.t("door.vision.class.${last.cls}") else copy.t("door.vision.class.other")
        out += copy.t("door.vision.saw", "what" to what)
        visions.mapNotNull { it.doorNumber }.lastOrNull()?.let { out += copy.t("door.vision.door_number", "text" to it) }
        visions.mapNotNull { it.signboard }.lastOrNull()?.let { out += copy.t("door.vision.signboard", "text" to it) }
        if (visions.all { it.blurred }) out += copy.t("door.vision.blurred")
        return out
    }
}

/** One frontage photo or keyframe upload, as the door screens read it. */
internal sealed class FrontageUpload {
    /** Stored (blurred when [vision] says so). */
    data class Stored(val documentId: String, val vision: DoorVision?) : FrontageUpload()

    /** Refused by the vision check: retake (422) or try again later (503). */
    data class Refused(val refusal: VisionCheck.Refusal) : FrontageUpload()

    /** Could not be read or sent (the connection): try again. */
    object Failed : FrontageUpload()

    companion object {
        /** Runs [call] (null: not stored) and reads a vision refusal from what it throws. */
        suspend fun of(call: suspend () -> Stored?): FrontageUpload = try {
            call() ?: Failed
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            VisionCheck.refusalOf(e)?.let { Refused(it) } ?: Failed
        }
    }
}

/** A scan keyframe the vision check refused: DoorScan.prepare stops and says so. */
internal class KeyframeRefused(val refusal: VisionCheck.Refusal) : RuntimeException(refusal.messageKey)
