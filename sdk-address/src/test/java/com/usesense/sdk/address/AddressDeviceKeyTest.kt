package com.usesense.sdk.address

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.evidence.BindingV2Evidence
import com.usesense.sdk.flows.CheckInAttestation
import com.usesense.sdk.flows.FlowsClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import com.usesense.sdk.flows.registerAndroidDeviceKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The Android device key (contract, "Android device key"): one key per
 * install signs a check-in's D and its selfie's binding v2 digest.
 * AndroidKeyStore is not on the JVM, so a software P-256 key stands in.
 */
@RunWith(RobolectricTestRunner::class)
class AddressDeviceKeyTest {

    /** A software EC P-256 key; records whether any key work ran on the main thread. */
    private class SoftwareKey(val chain: List<ByteArray> = listOf("leaf-der".toByteArray(), "root-der".toByteArray())) : DeviceKeyBackend {
        var pair: KeyPair? = null
        var onMain = false
        var signs = 0

        private fun note() {
            if (Looper.myLooper() == Looper.getMainLooper()) onMain = true
        }

        override fun publicKey(): PublicKey? = pair?.public.also { note() }

        override fun getOrCreate(): PublicKey {
            note()
            pair?.let { return it.public }
            val g = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            return g.generateKeyPair().also { pair = it }.public
        }

        override fun certificateChain(): List<ByteArray> = chain.also { note() }

        override fun sign(data: ByteArray): ByteArray {
            note()
            signs++
            return Signature.getInstance("SHA256withECDSA").run {
                initSign(pair!!.private)
                update(data)
                sign()
            }
        }
    }

    private class MemoryRegistry : DeviceKeyRegistry {
        val registered = mutableSetOf<String>()
        val rejected = mutableSetOf<String>()
        override fun isDeviceKeyRegistered(keyId: String, scope: String) = "$keyId|$scope" in registered
        override fun isDeviceKeyRegisteredAnywhere(keyId: String) = registered.any { it.startsWith("$keyId|") }
        override fun markDeviceKeyRegistered(keyId: String, scope: String) { registered += "$keyId|$scope" }
        override fun isDeviceKeyRejected(keyId: String) = keyId in rejected
        override fun markDeviceKeyRejected(keyId: String) { rejected += keyId }
        val refusedFor = mutableSetOf<String>()
        override fun isDeviceKeyRefusedFor(keyId: String, scope: String) = "$keyId|$scope" in refusedFor
        override fun markDeviceKeyRefusedFor(keyId: String, scope: String) { refusedFor += "$keyId|$scope" }
    }

    private lateinit var key: SoftwareKey
    private lateinit var registry: MemoryRegistry
    private val scope = AddressDeviceKey.windowScope("win_1")

    @Before
    fun setUp() {
        key = SoftwareKey()
        registry = MemoryRegistry()
        AddressDeviceKey.backendOverride = key
    }

    @After
    fun tearDown() {
        AddressDeviceKey.backendOverride = null
    }

    private fun verifies(publicKey: PublicKey, data: ByteArray, signatureB64: String): Boolean =
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(data)
            verify(Base64.getDecoder().decode(signatureB64))
        }

    private fun registered(): String = runBlocking {
        assertEquals(AddressDeviceKey.Registration.REGISTERED, AddressDeviceKey.register(registry, scope, {}))
        AddressDeviceKey.keyId(key.pair!!.public.encoded)
    }

    // ── The key ─────────────────────────────────────────────────────────────

    @Test
    fun `the key is the contract's alias and challenge`() {
        assertEquals("com.usesense.address.device.v1", AddressDeviceKey.ALIAS)
        assertEquals("usesense-address-device-key-v1", AddressDeviceKey.CHALLENGE)
        assertEquals("SHA256withECDSA", AddressDeviceKey.SIGNATURE_ALGORITHM)
    }

    @Test
    fun `key_id is base64url without padding of SHA-256 of the SPKI DER`() {
        // SHA-256("abc"), the FIPS 180-2 vector, as base64url without padding.
        assertEquals("ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0", AddressDeviceKey.keyId("abc".toByteArray()))
        val pub = key.getOrCreate()
        val id = AddressDeviceKey.keyId(pub.encoded)
        assertEquals(43, id.length)
        assertFalse(id.contains('=') || id.contains('+') || id.contains('/'))
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(pub.encoded)), id)
        assertEquals("X.509", pub.format)
    }

    @Test
    fun `the AndroidKeyStore key refuses to be made on the main thread`() {
        assertTrue(Looper.myLooper() == Looper.getMainLooper())
        try {
            AndroidKeyStoreDeviceKey().getOrCreate()
            fail()
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("main thread"))
        }
    }

    // ── The check-in: D (pinned worked example) ─────────────────────────────

    private val exampleNonce = "an_" + "A".repeat(43)
    private val exampleBurst = JSONObject(
        """{"burst_id":"3f2b8c1e-9a4d-4e7b-8c2a-1d5e6f7a8b9c","readings":[
            {"lat":6.601234,"lng":3.351511,"accuracy_m":12.5,"captured_at":"2026-12-01T19:00:01.000Z","mock":false},
            {"lat":-0.5,"lng":3.35,"accuracy_m":null,"captured_at":"2026-12-01T19:00:02.000Z"}]}""",
    )
    private val exampleD =
        "an_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA|3f2b8c1e-9a4d-4e7b-8c2a-1d5e6f7a8b9c|ses_7Qx2Lm9Pz|67637819fe0543c5b958f05221043072296de4d1d125ead0f7d68bd04cb2f3fa"
    private val exampleH = "5326645ffe826081e9f2d65902f0973ff4311b2e5b9fe2ea50faf47e5f1eed21"

    @Test
    fun `the device signature over the worked example's D verifies with the public key, and its signed digest is H`() = runBlocking {
        val d = CheckInAttestation.attestedData(exampleNonce, exampleBurst, "ses_7Qx2Lm9Pz")
        assertEquals(exampleD, d)
        assertEquals(exampleH, CheckInAttestation.sha256Hex(d))
        val id = registered()
        val signed = AddressDeviceKey.sign(registry, scope, d)!!
        assertEquals(id, signed.keyId)
        val pub = key.pair!!.public
        assertTrue(verifies(pub, d.toByteArray(Charsets.UTF_8), signed.signature))
        // The signed digest is H: the same signature verifies as a raw ECDSA signature over H.
        val h = MessageDigest.getInstance("SHA-256").digest(d.toByteArray(Charsets.UTF_8))
        assertEquals(exampleH, h.joinToString("") { "%02x".format(it) })
        assertTrue(Signature.getInstance("NONEwithECDSA").run { initVerify(pub); update(h); verify(Base64.getDecoder().decode(signed.signature)) })
        // Not over other data.
        assertFalse(verifies(pub, (d + "x").toByteArray(Charsets.UTF_8), signed.signature))
        // Standard base64 of a DER SEQUENCE.
        assertEquals(0x30, Base64.getDecoder().decode(signed.signature)[0].toInt())
    }

    @Test
    fun `a check-in carries device_key_id and device_signature over D beside the token when the key is registered`() = runBlocking {
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every { context.packageName } returns "com.example.app"
        val before = CheckInAttestation.tokenSource
        try {
            CheckInAttestation.tokenSource = { _, _ -> "tok.jws" }
            val id = registered()
            val a = CheckInAttestation.attest(context, exampleNonce, 0, exampleBurst, "ses_7Qx2Lm9Pz") { d -> AddressDeviceKey.sign(registry, scope, d) }!!
            assertEquals(
                setOf("kind", "nonce", "token", "package_name", "device_key_id", "device_signature"),
                a.keys().asSequence().toSet(),
            )
            assertEquals("play_integrity", a.getString("kind"))
            assertEquals("tok.jws", a.getString("token"))
            assertEquals(id, a.getString("device_key_id"))
            assertTrue(verifies(key.pair!!.public, exampleD.toByteArray(Charsets.UTF_8), a.getString("device_signature")))

            // Another organisation's window, where the key is not registered: no device fields.
            val other = CheckInAttestation.attest(context, exampleNonce, 0, exampleBurst, "ses_7Qx2Lm9Pz") { d ->
                AddressDeviceKey.sign(registry, AddressDeviceKey.windowScope("win_other"), d)
            }!!
            assertEquals(setOf("kind", "nonce", "token", "package_name"), other.keys().asSequence().toSet())
        } finally {
            CheckInAttestation.tokenSource = before
        }
    }

    @Test
    fun `a signer that fails or hangs leaves the check-in's attestation as it was, and no token means no attestation`() = runBlocking {
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every { context.packageName } returns "com.example.app"
        val before = CheckInAttestation.tokenSource
        try {
            CheckInAttestation.tokenSource = { _, _ -> "tok.jws" }
            val plain = setOf("kind", "nonce", "token", "package_name")
            val failed = CheckInAttestation.attest(context, exampleNonce, 0, exampleBurst, "ses_1") { throw IllegalStateException("keystore") }!!
            assertEquals(plain, failed.keys().asSequence().toSet())
            val started = System.currentTimeMillis()
            val hung = CheckInAttestation.attest(context, exampleNonce, 0, exampleBurst, "ses_1") { kotlinx.coroutines.delay(60_000); null }!!
            assertEquals(plain, hung.keys().asSequence().toSet())
            assertTrue("bounded by SIGN_WAIT_MS", System.currentTimeMillis() - started < AddressDeviceKey.SIGN_WAIT_MS + 2_000)
            assertEquals(plain, CheckInAttestation.attest(context, exampleNonce, 0, exampleBurst, "ses_1") { null }!!.keys().asSequence().toSet())
            CheckInAttestation.tokenSource = { _, _ -> null }
            registered()
            assertNull(CheckInAttestation.attest(context, exampleNonce, 0, exampleBurst, "ses_1") { d -> AddressDeviceKey.sign(registry, scope, d) })
        } finally {
            CheckInAttestation.tokenSource = before
        }
    }

    // ── The selfie: binding v2 ──────────────────────────────────────────────

    private val digest = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"

    @Test
    fun `binding v2 carries android_device over the lowercase hex digest once the key is registered`() = runBlocking {
        val id = registered()
        // Any registered scope: the face capture does not know the organisation.
        val signed = AddressDeviceKey.sign(registry, null, digest)!!
        val block = BindingV2Evidence(digest, integrityToken = "tok", androidDevice = BindingV2Evidence.AndroidDeviceSignature(signed.keyId, signed.signature)).toJson()
        assertEquals(setOf("version", "digest", "android", "android_device"), block.keys().asSequence().toSet())
        val device = block.getJSONObject("android_device")
        assertEquals(setOf("key_id", "signature"), device.keys().asSequence().toSet())
        assertEquals(id, device.getString("key_id"))
        assertTrue(verifies(key.pair!!.public, digest.toByteArray(Charsets.UTF_8), device.getString("signature")))
        // Also beside a binding error.
        val err = BindingV2Evidence(digest, errorName = "NoCloudProject", errorMessage = "x", androidDevice = BindingV2Evidence.AndroidDeviceSignature(id, signed.signature)).toJson()
        assertTrue(err.has("error") && err.has("android_device"))
    }

    @Test
    fun `without a registered key binding v2 is exactly what it was`() = runBlocking {
        assertNull("no key", AddressDeviceKey.sign(registry, null, digest))
        key.getOrCreate()
        assertNull("a key never registered", AddressDeviceKey.sign(registry, null, digest))
        assertEquals(0, key.signs)
        assertEquals(
            """{"version":"binding_v2","digest":"$digest","android":{"integrity_token":"tok"}}""",
            BindingV2Evidence(digest, integrityToken = "tok").toJson().toString(),
        )
    }

    // ── Registration ────────────────────────────────────────────────────────

    @Test
    fun `out of a run the key registers on the window's route with the observation token, key_id and the chain leaf first`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"registered":true,"security_level":"strongbox"}"""))
        server.start()
        try {
            val token = AddressToken("obs_1", "win_1", null, 0, server.url("/").toString())
            val r = AddressProgressActivity.registerDeviceKey(freshStore(), token)!!.await()
            assertEquals(AddressDeviceKey.Registration.REGISTERED, r)
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/v1/address/windows/win_1/attestation/android-device-key", req.path)
            assertEquals("Bearer obs_1", req.getHeader("Authorization"))
            val body = JSONObject(req.body.readUtf8())
            assertEquals(setOf("key_id", "certificate_chain"), body.keys().asSequence().toSet())
            assertEquals(AddressDeviceKey.keyId(key.pair!!.public.encoded), body.getString("key_id"))
            val chain = body.getJSONArray("certificate_chain")
            assertEquals(2, chain.length())
            assertEquals(Base64.getEncoder().encodeToString("leaf-der".toByteArray()), chain.getString(0))
            assertEquals(Base64.getEncoder().encodeToString("root-der".toByteArray()), chain.getString(1))
        } finally {
            server.shutdown()
        }
    }

    private fun freshStore(): AddressStore = AddressStore(ApplicationProvider.getApplicationContext()).also { it.clearAll() }

    @Test
    fun `in a run the key registers on the run's route with the run token`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"registered":true,"security_level":"tee"}"""))
        server.start()
        try {
            val client = FlowsClient("run_1", "sdk_tok", server.url("/").toString())
            assertEquals("run:run_1", AddressDeviceKey.runScope(client.runId))
            client.registerAndroidDeviceKey(AddressDeviceKey.registrationBody("kid", listOf(byteArrayOf(1, 2, 3))))
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/v1/sdk/flow-runs/run_1/address/attestation/android-device-key", req.path)
            assertEquals("Bearer sdk_tok", req.getHeader("Authorization"))
            assertEquals("""{"key_id":"kid","certificate_chain":["AQID"]}""", req.body.readUtf8())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a 503 is asked again at the next check-in, a success is not asked again`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"unavailable","code":"verifier_unavailable"}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setBody("""{"registered":true,"security_level":"tee"}"""))
        server.start()
        try {
            val token = AddressToken("obs_1", "win_1", null, 0, server.url("/").toString())
            val post: (JSONObject) -> Unit = { AddressClient(token.apiBaseUrl).registerAndroidDeviceKey(token, it) }
            assertEquals(AddressDeviceKey.Registration.RETRY_LATER, AddressDeviceKey.register(registry, scope, post))
            assertNull("not registered: nothing signed", AddressDeviceKey.sign(registry, scope, "d"))
            assertEquals("a network error", AddressDeviceKey.Registration.RETRY_LATER, AddressDeviceKey.register(registry, scope, post))
            assertEquals(AddressDeviceKey.Registration.REGISTERED, AddressDeviceKey.register(registry, scope, post))
            assertEquals(AddressDeviceKey.Registration.REGISTERED, AddressDeviceKey.register(registry, scope, post))
            assertEquals(3, server.requestCount)
            assertNotNull(AddressDeviceKey.sign(registry, scope, "d"))
            // Another organisation's window is registered on its own.
            server.enqueue(MockResponse().setBody("""{"registered":true,"security_level":"tee"}"""))
            assertEquals(AddressDeviceKey.Registration.REGISTERED, AddressDeviceKey.register(registry, AddressDeviceKey.windowScope("win_2"), post))
            assertEquals(4, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a 422 attestation_invalid is never asked again for this key in any scope and check-ins go on unbound`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":"chain","code":"attestation_invalid"}"""))
        server.start()
        try {
            val token = AddressToken("obs_1", "win_1", null, 0, server.url("/").toString())
            val post: (JSONObject) -> Unit = { AddressClient(token.apiBaseUrl).registerAndroidDeviceKey(token, it) }
            assertEquals(AddressDeviceKey.Registration.REJECTED, AddressDeviceKey.register(registry, scope, post))
            assertEquals(AddressDeviceKey.Registration.REJECTED, AddressDeviceKey.register(registry, scope, post))
            assertEquals(AddressDeviceKey.Registration.REJECTED, AddressDeviceKey.register(registry, AddressDeviceKey.windowScope("win_2"), post))
            assertEquals(1, server.requestCount)
            assertNull(AddressDeviceKey.sign(registry, scope, "d"))
            assertNull(AddressDeviceKey.sign(registry, null, "d"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a 422 app_mismatch is never asked again for that scope, but the key still registers and signs elsewhere`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":"not the pinned app","code":"app_mismatch"}"""))
        server.enqueue(MockResponse().setBody("""{"registered":true,"security_level":"tee"}"""))
        server.start()
        try {
            val token = AddressToken("obs_1", "win_1", null, 0, server.url("/").toString())
            val post: (JSONObject) -> Unit = { AddressClient(token.apiBaseUrl).registerAndroidDeviceKey(token, it) }
            val other = AddressDeviceKey.windowScope("win_2")
            assertEquals(AddressDeviceKey.Registration.APP_MISMATCH, AddressDeviceKey.register(registry, scope, post))
            assertEquals(AddressDeviceKey.Registration.APP_MISMATCH, AddressDeviceKey.register(registry, scope, post))
            assertEquals("not resent for that scope", 1, server.requestCount)
            assertTrue(registry.rejected.isEmpty())
            assertNull(AddressDeviceKey.sign(registry, scope, "d"))
            assertEquals(AddressDeviceKey.Registration.REGISTERED, AddressDeviceKey.register(registry, other, post))
            assertEquals(2, server.requestCount)
            assertNotNull(AddressDeviceKey.sign(registry, other, "d"))
            assertNull("still not for the refused scope", AddressDeviceKey.sign(registry, scope, "d"))
            assertEquals(AddressDeviceKey.Registration.APP_MISMATCH, AddressDeviceKey.register(registry, scope, post))
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the store keeps app_mismatch per scope and attestation_invalid per key`() {
        val store = freshStore()
        store.markDeviceKeyRefusedFor("k1", "window:a")
        assertTrue(AddressStore(ApplicationProvider.getApplicationContext()).isDeviceKeyRefusedFor("k1", "window:a"))
        assertFalse(store.isDeviceKeyRefusedFor("k1", "window:b"))
        assertFalse("a scope refusal is not a key refusal", store.isDeviceKeyRejected("k1"))
        store.markDeviceKeyRefusedFor("k2", "window:a")
        assertFalse("a new key starts again", store.isDeviceKeyRefusedFor("k1", "window:a"))
        store.clearAll()
    }

    @Test
    fun `a key that cannot be made or has no chain is unavailable, never thrown`() = runBlocking {
        val broken = object : DeviceKeyBackend {
            override fun publicKey(): PublicKey? = throw java.security.KeyStoreException("AndroidKeyStore not found")
            override fun getOrCreate(): PublicKey = throw java.security.KeyStoreException("AndroidKeyStore not found")
            override fun certificateChain(): List<ByteArray> = emptyList()
            override fun sign(data: ByteArray): ByteArray = throw IllegalStateException()
        }
        var posted = false
        assertEquals(AddressDeviceKey.Registration.UNAVAILABLE, AddressDeviceKey.register(registry, scope, { posted = true }, broken))
        assertNull(AddressDeviceKey.sign(registry, null, "d", broken))
        assertEquals(AddressDeviceKey.Registration.UNAVAILABLE, AddressDeviceKey.register(registry, scope, { posted = true }, SoftwareKey(chain = emptyList())))
        assertFalse(posted)
    }

    @Test
    fun `a registration that hangs never holds up the selfie past its short wait`() = runBlocking {
        val release = CountDownLatch(1)
        val running = AddressDeviceKey.registerAsync(registry, scope, { release.await(30, TimeUnit.SECONDS) })
        val started = System.currentTimeMillis()
        assertNull(AddressDeviceKey.awaitAtMost(running, 200))
        assertTrue(System.currentTimeMillis() - started < 2_000)
        assertNull("not registered yet: the selfie is not signed", AddressDeviceKey.sign(registry, null, digest))
        release.countDown()
        // Done later: the check-in's own signature can still use it.
        assertEquals(AddressDeviceKey.Registration.REGISTERED, running.await())
        assertNotNull(AddressDeviceKey.sign(registry, scope, "d"))
        assertNull(AddressDeviceKey.awaitAtMost(null))
    }

    @Test
    fun `key work runs off the main thread even when asked from it`() = runBlocking {
        assertTrue("Robolectric's test thread is the main thread", Looper.myLooper() == Looper.getMainLooper())
        AddressDeviceKey.register(registry, scope, {})
        AddressDeviceKey.sign(registry, scope, "d")
        AddressDeviceKey.registerAsync(registry, AddressDeviceKey.windowScope("w2"), {}).await()
        assertEquals(1, key.signs)
        assertFalse(key.onMain)
    }

    // ── The store ───────────────────────────────────────────────────────────

    @Test
    fun `the store remembers registrations per scope and refusals per key, and a new key starts again`() {
        val store = freshStore()
        assertFalse(store.isDeviceKeyRegistered("k1", "window:a"))
        store.markDeviceKeyRegistered("k1", "window:a")
        assertTrue(store.isDeviceKeyRegistered("k1", "window:a"))
        assertFalse(store.isDeviceKeyRegistered("k1", "window:b"))
        assertTrue(store.isDeviceKeyRegisteredAnywhere("k1"))
        assertFalse(store.isDeviceKeyRegisteredAnywhere("k2"))
        // Read back by a new instance (it persists).
        val again = AddressStore(ApplicationProvider.getApplicationContext())
        assertTrue(again.isDeviceKeyRegistered("k1", "window:a"))
        again.markDeviceKeyRegistered("k2", "run:r")
        assertFalse("the lost key's registrations go", again.isDeviceKeyRegisteredAnywhere("k1"))
        assertTrue(again.isDeviceKeyRegistered("k2", "run:r"))
        assertFalse(again.isDeviceKeyRejected("k2"))
        again.markDeviceKeyRejected("k2")
        assertTrue(again.isDeviceKeyRejected("k2"))
        again.clearAll()
    }
}
