package com.usesense.sdk.address

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Seals and opens small values. The real one is an Android Keystore AES key. */
internal interface SecretBox {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/**
 * AES-256-GCM under a key that lives only in the Android Keystore (SDK-8:
 * "stored in the Android Keystore-encrypted store"). The key never leaves
 * the Keystore and is not exportable; each value carries its own random IV.
 * No new dependency: `androidx.security:security-crypto` is not needed for this.
 */
internal class KeystoreSecretBox(private val alias: String = ALIAS) : SecretBox {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val iv = cipher.iv
        return byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        val ivLen = sealed[0].toInt()
        val iv = sealed.copyOfRange(1, 1 + ivLen)
        val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return cipher.doFinal(sealed, 1 + ivLen, sealed.size - 1 - ivLen)
    }

    fun deleteKey() {
        runCatching { KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(alias) }
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        const val ALIAS = "com.usesense.address.store"
    }
}

/**
 * What the address module keeps on the device: the tokens, one per window
 * (encrypted), and the local notifications it has scheduled (so they can be
 * cancelled, and set again after the app restarts). Nothing else: no
 * address, no position.
 */
internal class AddressStore(
    context: Context,
    private val box: SecretBox = boxOverride ?: KeystoreSecretBox(),
) : DeviceKeyRegistry {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val appContext: Context = context.applicationContext

    /**
     * The binding id lives here, outside Auto Backup and device-to-device
     * transfer (noBackupFilesDir): a phone restored from this one's backup
     * makes its own id instead of presenting this install's.
     */
    private val bindingFile = java.io.File(context.applicationContext.noBackupFilesDir, BINDING_FILE)

    /**
     * The tokens held, one per window, and which window the screen shows.
     * A link for another window never replaces a held token: each window
     * keeps its own (A3), and which one is current changes only when the
     * person opens a check they already hold, or confirms the switch.
     */
    private class Tokens(val current: String?, val byWindow: Map<String, AddressToken>)

    private fun readTokens(nowMs: Long): Tokens {
        memoryTokens?.let { m -> return prune(m, nowMs, persist = false) }
        val raw = prefs.getString(KEY_TOKENS, null)
        if (raw != null) {
            val t = runCatching {
                val o = JSONObject(String(box.open(Base64.decode(raw, Base64.NO_WRAP)), Charsets.UTF_8))
                val arr = o.optJSONArray("tokens") ?: JSONArray()
                val map = LinkedHashMap<String, AddressToken>()
                for (i in 0 until arr.length()) {
                    val tok = arr.optJSONObject(i)?.let(AddressToken::fromJson) ?: continue
                    map[tok.windowId ?: continue] = tok
                }
                Tokens(o.optStringOrNull("current"), map)
            }.getOrNull()
            if (t == null) {
                // Unreadable (the key was lost with a backup restore): forget them.
                prefs.edit().remove(KEY_TOKENS).apply()
                return Tokens(null, emptyMap())
            }
            return prune(t, nowMs, persist = true)
        }
        // A single token kept by an earlier build of this branch.
        val legacy = prefs.getString(KEY_TOKEN, null) ?: return Tokens(null, emptyMap())
        prefs.edit().remove(KEY_TOKEN).apply()
        val tok = runCatching {
            AddressToken.fromJson(JSONObject(String(box.open(Base64.decode(legacy, Base64.NO_WRAP)), Charsets.UTF_8)))
        }.getOrNull()
        val w = tok?.windowId
        if (tok == null || w == null || tok.isExpired(nowMs)) return Tokens(null, emptyMap())
        val t = Tokens(w, mapOf(w to tok))
        writeTokens(t)
        return t
    }

    /** Expired tokens go, and a current window whose token went points at none. */
    private fun prune(t: Tokens, nowMs: Long, persist: Boolean): Tokens {
        val live = t.byWindow.filterValues { !it.isExpired(nowMs) }
        if (live.size == t.byWindow.size) return t
        val pruned = Tokens(t.current?.takeIf { it in live }, live)
        if (persist) writeTokens(pruned) else memoryTokens = pruned
        return pruned
    }

    /**
     * Keeps the tokens sealed. On a phone whose Keystore cannot be used they
     * are held in memory for this process only, never written in the clear;
     * the person opens the link again after the app restarts.
     */
    private fun writeTokens(t: Tokens) {
        if (t.byWindow.isEmpty()) {
            memoryTokens = null
            prefs.edit().remove(KEY_TOKENS).apply()
            return
        }
        val json = JSONObject()
            .put("current", t.current ?: JSONObject.NULL)
            .put("tokens", JSONArray(t.byWindow.values.map { it.toJson() }))
        val sealed = runCatching { box.seal(json.toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
        if (sealed == null) {
            prefs.edit().remove(KEY_TOKENS).apply()
            memoryTokens = t
            return
        }
        memoryTokens = null
        prefs.edit().putString(KEY_TOKENS, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    /**
     * The token of the window the screen shows: the current window's, or the
     * only one held. Null when there is none, it cannot be read, or it has
     * expired.
     */
    fun token(nowMs: Long = System.currentTimeMillis()): AddressToken? {
        val t = readTokens(nowMs)
        t.current?.let { c -> t.byWindow[c]?.let { return it } }
        return t.byWindow.values.singleOrNull()
    }

    /** The held token for [windowId], or null. */
    fun tokenFor(windowId: String, nowMs: Long = System.currentTimeMillis()): AddressToken? = readTokens(nowMs).byWindow[windowId]

    /** Every window token held. */
    fun tokens(nowMs: Long = System.currentTimeMillis()): List<AddressToken> = readTokens(nowMs).byWindow.values.toList()

    /**
     * Keeps a window's token (replacing only that window's) and makes its
     * window the current one. A token with no window is not kept here.
     */
    fun saveToken(token: AddressToken) {
        val w = token.windowId ?: return
        val t = readTokens(System.currentTimeMillis())
        writeTokens(Tokens(w, LinkedHashMap(t.byWindow).apply { put(w, token) }))
        // Hosted push: a token the app already handed over covers this window too.
        AddressPush.onWindowSaved(appContext, token)
    }

    /** Shows [windowId] from now on, when its token is held. */
    fun setCurrent(windowId: String) {
        val t = readTokens(System.currentTimeMillis())
        if (windowId in t.byWindow && t.current != windowId) writeTokens(Tokens(windowId, t.byWindow))
    }

    /** Forgets [windowId]'s token (the current window's when null). */
    fun clearToken(windowId: String? = null) {
        val t = readTokens(System.currentTimeMillis())
        val w = windowId ?: t.current ?: t.byWindow.keys.singleOrNull() ?: return
        val left = LinkedHashMap(t.byWindow).apply { remove(w) }
        writeTokens(Tokens(if (t.current == w) left.keys.singleOrNull() else t.current, left))
    }

    /**
     * An address token from a claim prompt, kept sealed while its screen is
     * open, so a recreated screen still has it (A9). The code it came from
     * is single use. Forgotten when the screen closes for good.
     */
    fun claimToken(nowMs: Long = System.currentTimeMillis()): AddressToken? = sealedSlot(KEY_CLAIM, nowMs)

    fun saveClaimToken(token: AddressToken?) = writeSlot(KEY_CLAIM, token)

    /**
     * A window token from a link for another window, waiting for the person
     * to confirm the switch (A3). Sealed, like the others.
     */
    fun pendingToken(nowMs: Long = System.currentTimeMillis()): AddressToken? = sealedSlot(KEY_PENDING, nowMs)

    fun savePendingToken(token: AddressToken?) = writeSlot(KEY_PENDING, token)

    private fun sealedSlot(key: String, nowMs: Long): AddressToken? {
        memorySlots[key]?.let { t -> return t.takeIf { !it.isExpired(nowMs) } }
        val raw = prefs.getString(key, null) ?: return null
        val t = runCatching {
            AddressToken.fromJson(JSONObject(String(box.open(Base64.decode(raw, Base64.NO_WRAP)), Charsets.UTF_8)))
        }.getOrNull()
        if (t == null || t.isExpired(nowMs)) {
            prefs.edit().remove(key).apply()
            return null
        }
        return t
    }

    private fun writeSlot(key: String, token: AddressToken?) {
        memorySlots.remove(key)
        if (token == null) {
            prefs.edit().remove(key).apply()
            return
        }
        val sealed = runCatching { box.seal(token.toJson().toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
        if (sealed == null) {
            prefs.edit().remove(key).apply()
            memorySlots[key] = token
            return
        }
        prefs.edit().putString(key, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    /**
     * The run token of an observation setup in progress, sealed like the
     * others, so a setup screen recreated after a process death can finish
     * the setup call (M3). Only for [runId]; forgotten when setup closes.
     */
    fun setupRunToken(runId: String, nowMs: Long = System.currentTimeMillis()): String? =
        sealedSlot(KEY_SETUP_RUN, nowMs)?.takeIf { it.claimId == runId && it.type == SETUP_RUN }?.token

    fun saveSetupRunToken(runId: String, token: String, apiBaseUrl: String) =
        writeSlot(KEY_SETUP_RUN, AddressToken(token, null, runId, 0L, apiBaseUrl, SETUP_RUN))

    /** Forgets [runId]'s setup token; a later setup's token is left alone. */
    fun clearSetupRunToken(runId: String) {
        if (setupRunToken(runId) != null) writeSlot(KEY_SETUP_RUN, null)
    }

    /** Windows the server said have ended: their reminders are not shown (A4). */
    fun endedWindows(): Set<String> = prefs.getStringSet(KEY_ENDED, emptySet()).orEmpty()

    fun markEnded(windowId: String) {
        prefs.edit().putStringSet(KEY_ENDED, endedWindows() + windowId).apply()
    }

    /** True when a reminder for [windowId] may still be shown: its token is held and it has not ended. */
    fun windowActive(windowId: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (windowId == null) return token(nowMs) != null
        return windowId !in endedWindows() && tokenFor(windowId, nowMs) != null
    }

    /**
     * The binding an exchange is tied to (`binding`, 8 to 128 of
     * `A-Za-z0-9._:-`): a random id made once per install and kept until
     * [clearAll]. Repeating an exchange with it returns the same token.
     */
    fun bindingId(): String {
        // An id an earlier version kept in the (backed up) preferences is dropped, not moved.
        if (prefs.contains(KEY_BINDING)) prefs.edit().remove(KEY_BINDING).apply()
        runCatching { bindingFile.readText().trim() }.getOrNull()?.takeIf { BINDING.matches(it) }?.let { return it }
        val id = "android:" + java.util.UUID.randomUUID().toString()
        runCatching { bindingFile.writeText(id) }
        return id
    }

    /** The prompts still to show. Sealed too: a body may name the area (NT-6). */
    fun scheduled(): List<LocalPrompt> {
        val raw = prefs.getString(KEY_SCHEDULED, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(String(box.open(Base64.decode(raw, Base64.NO_WRAP)), Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(LocalPrompt::fromStored) }
        }.getOrDefault(emptyList())
    }

    fun saveScheduled(prompts: List<LocalPrompt>) {
        val sealed = if (prompts.isEmpty()) {
            null
        } else {
            runCatching { box.seal(JSONArray(prompts.map { it.toJson() }).toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
        }
        if (sealed == null) prefs.edit().remove(KEY_SCHEDULED).apply()
        else prefs.edit().putString(KEY_SCHEDULED, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    /** The purposes withdrawn on this device, so the screen shows them as stopped. */
    fun withdrawn(): Set<String> = prefs.getStringSet(KEY_WITHDRAWN, emptySet()).orEmpty()

    fun addWithdrawn(purpose: String) {
        prefs.edit().putStringSet(KEY_WITHDRAWN, withdrawn() + purpose).apply()
    }

    /**
     * The device key's registrations (contract, "Android device key"):
     * `<key_id>|<scope>` for each scope it was registered with, and the key
     * ids the server refused. Not secret: the key id is a hash of a public key.
     */
    override fun isDeviceKeyRegistered(keyId: String, scope: String): Boolean =
        "$keyId|$scope" in prefs.getStringSet(KEY_DEVICE_REGISTERED, emptySet()).orEmpty()

    override fun isDeviceKeyRegisteredAnywhere(keyId: String): Boolean =
        prefs.getStringSet(KEY_DEVICE_REGISTERED, emptySet()).orEmpty().any { it.startsWith("$keyId|") }

    override fun markDeviceKeyRegistered(keyId: String, scope: String) {
        // Only the current key's registrations are kept: a key made after a loss starts again.
        val kept = prefs.getStringSet(KEY_DEVICE_REGISTERED, emptySet()).orEmpty().filter { it.startsWith("$keyId|") }.toSet()
        prefs.edit().putStringSet(KEY_DEVICE_REGISTERED, kept + "$keyId|$scope").apply()
    }

    override fun isDeviceKeyRejected(keyId: String): Boolean =
        keyId in prefs.getStringSet(KEY_DEVICE_REJECTED, emptySet()).orEmpty()

    override fun markDeviceKeyRejected(keyId: String) {
        prefs.edit().putStringSet(KEY_DEVICE_REJECTED, prefs.getStringSet(KEY_DEVICE_REJECTED, emptySet()).orEmpty() + keyId).apply()
    }

    override fun isDeviceKeyRefusedFor(keyId: String, scope: String): Boolean =
        "$keyId|$scope" in prefs.getStringSet(KEY_DEVICE_REFUSED_SCOPES, emptySet()).orEmpty()

    override fun markDeviceKeyRefusedFor(keyId: String, scope: String) {
        val kept = prefs.getStringSet(KEY_DEVICE_REFUSED_SCOPES, emptySet()).orEmpty().filter { it.startsWith("$keyId|") }.toSet()
        prefs.edit().putStringSet(KEY_DEVICE_REFUSED_SCOPES, kept + "$keyId|$scope").apply()
    }

    /** Everything the module holds goes. */
    fun clearAll() {
        memoryTokens = null
        memorySlots.clear()
        prefs.edit().clear().apply()
        runCatching { bindingFile.delete() }
    }

    companion object {
        /** Tokens kept for this process only, when the Keystore cannot seal them. */
        @Volatile private var memoryTokens: Tokens? = null
        private val memorySlots = java.util.concurrent.ConcurrentHashMap<String, AddressToken>()

        /** Tests only: Robolectric has no AndroidKeyStore. */
        @Volatile internal var boxOverride: SecretBox? = null

        /** True when reminders are kept: cheap (no Keystore), so an app without any returns at once. */
        @JvmStatic
        fun hasScheduled(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_SCHEDULED)

        const val PREFS = "com.usesense.address"
        /** One token, as an earlier build kept it; read once and moved to [KEY_TOKENS]. */
        private const val KEY_TOKEN = "token"
        private const val KEY_TOKENS = "tokens"
        private const val KEY_CLAIM = "claim_token"
        private const val KEY_PENDING = "pending_token"
        private const val KEY_SETUP_RUN = "setup_run_token"
        /** The token type of [setupRunToken]'s slot: a Flow run token, never an address token. */
        private const val SETUP_RUN = "flow_run"
        private const val KEY_ENDED = "ended_windows"
        private const val KEY_SCHEDULED = "scheduled"
        private const val KEY_WITHDRAWN = "withdrawn"
        private const val KEY_BINDING = "binding"
        private const val KEY_DEVICE_REGISTERED = "device_key_registered"
        private const val KEY_DEVICE_REJECTED = "device_key_rejected"
        private const val KEY_DEVICE_REFUSED_SCOPES = "device_key_refused_scopes"
        const val BINDING_FILE = "com.usesense.address.binding"
        val BINDING = Regex("^[A-Za-z0-9._:-]{8,128}$")
    }
}
