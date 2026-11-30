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
 * What the address module keeps on the device: the token (encrypted) and the
 * local notifications it has scheduled (so they can be cancelled, and set
 * again after the app restarts). Nothing else: no address, no position.
 */
internal class AddressStore(
    context: Context,
    private val box: SecretBox = boxOverride ?: KeystoreSecretBox(),
) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The binding id lives here, outside Auto Backup and device-to-device
     * transfer (noBackupFilesDir): a phone restored from this one's backup
     * makes its own id instead of presenting this install's.
     */
    private val bindingFile = java.io.File(context.applicationContext.noBackupFilesDir, BINDING_FILE)

    /** The held token, or null when there is none, it cannot be read, or it has expired. */
    fun token(nowMs: Long = System.currentTimeMillis()): AddressToken? {
        memoryToken?.let { t -> if (t.isExpired(nowMs)) memoryToken = null else return t }
        val raw = prefs.getString(KEY_TOKEN, null) ?: return null
        val t = runCatching {
            AddressToken.fromJson(JSONObject(String(box.open(Base64.decode(raw, Base64.NO_WRAP)), Charsets.UTF_8)))
        }.getOrNull()
        if (t == null || t.isExpired(nowMs)) {
            // Unreadable (the key was lost with a backup restore) or expired: forget it.
            prefs.edit().remove(KEY_TOKEN).apply()
            return null
        }
        return t
    }

    /**
     * Keeps the token sealed. On a phone whose Keystore cannot be used, the
     * token is held in memory for this process only, never written in the
     * clear; the person opens the link again after the app restarts.
     */
    fun saveToken(token: AddressToken) {
        val sealed = runCatching { box.seal(token.toJson().toString().toByteArray(Charsets.UTF_8)) }.getOrNull()
        if (sealed == null) {
            prefs.edit().remove(KEY_TOKEN).apply()
            memoryToken = token
            return
        }
        memoryToken = null
        prefs.edit().putString(KEY_TOKEN, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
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

    fun clearToken() {
        memoryToken = null
        prefs.edit().remove(KEY_TOKEN).apply()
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

    /** Everything the module holds goes. */
    fun clearAll() {
        memoryToken = null
        prefs.edit().clear().apply()
        runCatching { bindingFile.delete() }
    }

    companion object {
        /** A token kept for this process only, when the Keystore cannot seal it. */
        @Volatile private var memoryToken: AddressToken? = null

        /** Tests only: Robolectric has no AndroidKeyStore. */
        @Volatile internal var boxOverride: SecretBox? = null

        const val PREFS = "com.usesense.address"
        private const val KEY_TOKEN = "token"
        private const val KEY_SCHEDULED = "scheduled"
        private const val KEY_WITHDRAWN = "withdrawn"
        private const val KEY_BINDING = "binding"
        const val BINDING_FILE = "com.usesense.address.binding"
        val BINDING = Regex("^[A-Za-z0-9._:-]{8,128}$")
    }
}
