package com.usesense.sdk.address

import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.usesense.sdk.flows.FlowError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * The install's key operations. AndroidKeyStore is not on the JVM, so tests
 * give a software EC key instead ([AddressDeviceKey.backendOverride]).
 */
internal interface DeviceKeyBackend {
    /** The key's public key, or null when there is none. Never makes one. */
    fun publicKey(): PublicKey?

    /** The key's public key, making the key first when there is none. Slow (StrongBox: up to seconds). */
    fun getOrCreate(): PublicKey

    /** The key's certificate chain as DER, leaf first; empty when there is none. */
    fun certificateChain(): List<ByteArray>

    /** A DER SHA256withECDSA signature over [data]. */
    fun sign(data: ByteArray): ByteArray
}

/** What the module remembers of the key's registrations (kept by [AddressStore]). */
internal interface DeviceKeyRegistry {
    fun isDeviceKeyRegistered(keyId: String, scope: String): Boolean

    /** True when the key was registered with any scope on this install. */
    fun isDeviceKeyRegisteredAnywhere(keyId: String): Boolean

    fun markDeviceKeyRegistered(keyId: String, scope: String)

    fun isDeviceKeyRejected(keyId: String): Boolean

    fun markDeviceKeyRejected(keyId: String)

    /** True when the server refused the key for [scope] only (`app_mismatch`). */
    fun isDeviceKeyRefusedFor(keyId: String, scope: String): Boolean

    fun markDeviceKeyRefusedFor(keyId: String, scope: String)
}

/**
 * The hardware-backed device key in AndroidKeyStore (contract, "Android
 * device key"): EC P-256, sign only, SHA-256, no user authentication,
 * StrongBox when the phone has it and TEE otherwise, attested over
 * [AddressDeviceKey.CHALLENGE]. Never exported. Every call may block: never
 * call it on the main thread.
 */
internal class AndroidKeyStoreDeviceKey(private val alias: String = AddressDeviceKey.ALIAS) : DeviceKeyBackend {
    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun publicKey(): PublicKey? = keyStore().getCertificate(alias)?.publicKey

    override fun getOrCreate(): PublicKey {
        check(Looper.myLooper() != Looper.getMainLooper()) { "device key made on the main thread" }
        publicKey()?.let { return it }
        return try {
            generate(strongBox = true)
        } catch (e: Exception) {
            Log.i(TAG, "StrongBox key not made (${e.javaClass.simpleName}), making a TEE key")
            runCatching { keyStore().deleteEntry(alias) }
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean): PublicKey {
        // A fresh builder each time: setIsStrongBoxBacked changes the builder it is called on.
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
            .setAttestationChallenge(AddressDeviceKey.CHALLENGE.toByteArray(Charsets.UTF_8))
            .apply { if (strongBox) setIsStrongBoxBacked(true) }
            .build()
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        gen.initialize(spec)
        return gen.generateKeyPair().public
    }

    override fun certificateChain(): List<ByteArray> = keyStore().getCertificateChain(alias)?.map { it.encoded }.orEmpty()

    override fun sign(data: ByteArray): ByteArray {
        val key = keyStore().getKey(alias, null) as? PrivateKey ?: error("no device key")
        return Signature.getInstance(AddressDeviceKey.SIGNATURE_ALGORITHM).run {
            initSign(key)
            update(data)
            sign()
        }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TAG = "UseSense.DeviceKey"
    }
}

/**
 * One device key per install signs both a check-in and the selfie it was
 * taken with, so the server can tell one phone did both (contract, "Android
 * device key"). Nothing here can hold up or fail a check-in: a key that
 * cannot be made, a registration that fails, or a signature that cannot be
 * had leaves the check-in and the face capture exactly as they are without
 * a key. All key work runs on [dispatcher], never on the main thread.
 */
internal object AddressDeviceKey {
    const val ALIAS = "com.usesense.address.device.v1"
    const val CHALLENGE = "usesense-address-device-key-v1"
    const val SIGNATURE_ALGORITHM = "SHA256withECDSA"

    /** The registration answer that means this key will never verify: not asked again anywhere. */
    const val ATTESTATION_INVALID = "attestation_invalid"

    /** The attesting app is not this organisation's pinned app: not asked again for that scope only. */
    const val APP_MISMATCH = "app_mismatch"

    /** How long the face capture waits for a registration still running when it starts. */
    const val REGISTRATION_WAIT_MS = 2_000L

    /** The most one signature may take before the check-in or capture goes on without it. */
    const val SIGN_WAIT_MS = 3_000L

    private const val TAG = "UseSense.DeviceKey"

    /** Tests only: a software key. */
    @Volatile internal var backendOverride: DeviceKeyBackend? = null

    /** Where key work runs; tests may replace it. */
    @Volatile internal var dispatcher: CoroutineDispatcher = Dispatchers.IO

    fun backend(): DeviceKeyBackend = backendOverride ?: AndroidKeyStoreDeviceKey()

    /** Registrations and signatures outlive a caller that stops waiting for them. */
    private val work = CoroutineScope(SupervisorJob())
    private val lock = Mutex()

    /** `key_id`: base64url without padding of SHA-256 of the public key's SPKI DER. */
    @JvmStatic
    fun keyId(publicKeySpki: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKeySpki))

    /** `{key_id, certificate_chain: [base64 DER, leaf first, ..., root]}`. */
    @JvmStatic
    fun registrationBody(keyId: String, chain: List<ByteArray>): JSONObject = JSONObject()
        .put("key_id", keyId)
        .put("certificate_chain", JSONArray(chain.map { Base64.getEncoder().encodeToString(it) }))

    enum class Registration {
        REGISTERED,

        /** 422 `attestation_invalid`: the server will never accept this key. Check-ins go on unbound. */
        REJECTED,

        /** 422 `app_mismatch`: not this organisation's pinned app. Other scopes may still register. */
        APP_MISMATCH,

        /** 503, the network, or anything else: asked again at the next check-in. */
        RETRY_LATER,

        /** No key could be made or read on this phone. */
        UNAVAILABLE,
    }

    /**
     * Makes the key when there is none and registers it for [scope] (one
     * organisation's window or run) through [post], once: a scope it is
     * already registered for is not asked again. [post] throws a
     * [FlowError] for an answer that is not 2xx. Never throws.
     */
    suspend fun register(registry: DeviceKeyRegistry, scope: String, post: (JSONObject) -> Unit, backend: DeviceKeyBackend = backend()): Registration =
        try {
            kotlinx.coroutines.withContext(dispatcher) { lock.withLock { registerLocked(registry, scope, post, backend) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "device key registration skipped (${e.javaClass.simpleName})")
            Registration.RETRY_LATER
        }

    private fun registerLocked(registry: DeviceKeyRegistry, scope: String, post: (JSONObject) -> Unit, backend: DeviceKeyBackend): Registration {
        val publicKey = try {
            backend.getOrCreate()
        } catch (e: Throwable) {
            Log.w(TAG, "device key not available (${e.javaClass.simpleName})")
            return Registration.UNAVAILABLE
        }
        val id = keyId(publicKey.encoded)
        if (registry.isDeviceKeyRejected(id)) return Registration.REJECTED
        if (registry.isDeviceKeyRegistered(id, scope)) return Registration.REGISTERED
        if (registry.isDeviceKeyRefusedFor(id, scope)) return Registration.APP_MISMATCH
        val chain = runCatching { backend.certificateChain() }.getOrDefault(emptyList())
        if (chain.isEmpty()) {
            Log.w(TAG, "device key has no certificate chain")
            return Registration.UNAVAILABLE
        }
        return try {
            post(registrationBody(id, chain))
            registry.markDeviceKeyRegistered(id, scope)
            Log.i(TAG, "device key registered")
            Registration.REGISTERED
        } catch (e: FlowError) {
            if (e.serverCode == ATTESTATION_INVALID) {
                registry.markDeviceKeyRejected(id)
                Log.w(TAG, "device key refused by the server (attestation_invalid); check-ins go on without it")
                Registration.REJECTED
            } else if (e.serverCode == APP_MISMATCH) {
                registry.markDeviceKeyRefusedFor(id, scope)
                Log.w(TAG, "device key refused for this organisation (app_mismatch); its check-ins go on without it")
                Registration.APP_MISMATCH
            } else {
                Log.w(TAG, "device key registration failed (${e.serverCode ?: e.code.wire}); trying again at the next check-in")
                Registration.RETRY_LATER
            }
        } catch (e: Throwable) {
            Log.w(TAG, "device key registration failed (${e.javaClass.simpleName}); trying again at the next check-in")
            Registration.RETRY_LATER
        }
    }

    /** Starts [register] without waiting for it; the result is there when it is done. */
    fun registerAsync(registry: DeviceKeyRegistry, scope: String, post: (JSONObject) -> Unit, backend: DeviceKeyBackend = backend()): Deferred<Registration> =
        work.async(dispatcher) { register(registry, scope, post, backend) }

    /** Waits for [registration] at most [ms]; null when it is still running. Never throws. */
    suspend fun awaitAtMost(registration: Deferred<Registration>?, ms: Long = REGISTRATION_WAIT_MS): Registration? {
        registration ?: return null
        return try {
            withTimeoutOrNull(ms) { registration.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** A key id and a base64 (standard) DER SHA256withECDSA signature. */
    data class Signed(val keyId: String, val signature: String)

    /**
     * Signs the UTF-8 bytes of [text] when the key exists and is registered
     * for [scope] (for any scope when null), within [SIGN_WAIT_MS]. Never
     * makes a key; null when there is no registered key, it was refused, or
     * the signature could not be had. Never throws.
     */
    suspend fun sign(registry: DeviceKeyRegistry, scope: String?, text: String, backend: DeviceKeyBackend = backend()): Signed? {
        val job = work.async(dispatcher) { signNow(registry, scope, text, backend) }
        return try {
            withTimeoutOrNull(SIGN_WAIT_MS) { job.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun signNow(registry: DeviceKeyRegistry, scope: String?, text: String, backend: DeviceKeyBackend): Signed? = try {
        val publicKey = backend.publicKey()
        val id = publicKey?.let { keyId(it.encoded) }
        val registered = id != null && !registry.isDeviceKeyRejected(id) &&
            (if (scope == null) registry.isDeviceKeyRegisteredAnywhere(id) else registry.isDeviceKeyRegistered(id, scope))
        if (id == null || !registered) {
            null
        } else {
            Signed(id, Base64.getEncoder().encodeToString(backend.sign(text.toByteArray(Charsets.UTF_8))))
        }
    } catch (e: Throwable) {
        Log.w(TAG, "device key signature not made (${e.javaClass.simpleName})")
        null
    }

    /** The registration scope of a window, out of a run. */
    @JvmStatic
    fun windowScope(windowId: String): String = "window:$windowId"

    /** The registration scope of a Flow run. */
    @JvmStatic
    fun runScope(runId: String): String = "run:$runId"
}
