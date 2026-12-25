package com.usesense.sdk.address

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.usesense.sdk.flows.FlowError
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Reverses its input: enough to prove nothing is written in the clear. Robolectric has no AndroidKeyStore. */
private class FakeBox : SecretBox {
    override fun seal(plain: ByteArray) = plain.reversedArray()
    override fun open(sealed: ByteArray) = sealed.reversedArray()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AddressModuleTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var store: AddressStore
    private val now = 1_764_500_000_000L // 2025-11-30T10:53:20Z

    @Before
    fun setUp() {
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        store = AddressStore(app, FakeBox())
        AddressCheck.configure("acmebank")
    }

    @After
    fun resetScheme() = AddressCheck.resetForTest()

    private fun declare(vararg permissions: String) {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).requestedPermissions = arrayOf(*permissions)
    }

    // ── Deep link (relay.ts) ─────────────────────────────────────────────────

    @Test
    fun `the relay's deep link is parsed on the configured scheme only, and nothing else is taken for one (D2)`() {
        val link = AddressDeepLink.parse(Uri.parse("acmebank://prompt?n=ntf_1&a=open_progress&w=win_1&c=clm_1&code=abcDEF123456"), "acmebank")!!
        assertEquals(AddressDeepLink("ntf_1", "open_progress", "win_1", "clm_1", "abcDEF123456", "acmebank"), link)
        assertNull("no scheme configured: nothing is taken", AddressDeepLink.parse(Uri.parse("acmebank://prompt?code=abcDEF123456"), null))
        assertNull("the old shared scheme is not ours", AddressDeepLink.parse(Uri.parse("usesense-address://prompt?code=abcDEF123456"), "acmebank"))
        assertNull("another app's scheme", AddressDeepLink.parse(Uri.parse("otherbank://prompt?code=abcDEF123456"), "acmebank"))
        assertNull(AddressDeepLink.parse(Uri.parse("https://prompt?code=abcDEF123456"), "acmebank"))
        assertNull(AddressDeepLink.parse(Uri.parse("acmebank://other?code=abcDEF123456"), "acmebank"))
        val odd = AddressDeepLink.parse(Uri.parse("acmebank://prompt?n=ntf_1&code=%3Cscript%3E&w=a%20b"), "acmebank")!!
        assertNull("a value of the wrong shape is dropped", odd.exchangeCode)
        assertNull(odd.windowId)
    }

    @Test
    fun `configure trims and lowercases, never throws, and sets only a scheme the server accepts (D2, FS4)`() {
        for (ok in listOf("acmebank", "acme-bank.app", "a1+b", "abc", "x".repeat(64))) {
            assertTrue(ok, AddressCheck.configure(ok))
            assertEquals(ok, AddressCheck.deepLinkScheme)
        }
        assertTrue(AddressCheck.configure("AcmeBank"))
        assertEquals("acmebank", AddressCheck.deepLinkScheme)
        assertTrue(AddressCheck.configure("  ACME-Bank.App \n"))
        assertEquals("acme-bank.app", AddressCheck.deepLinkScheme)
        for (bad in listOf(
            "usesense-address", "usesense", "usesense-foo", "USESENSE-Address", "http", "HTTPS", "intent", "market", "content", "tel", "geo",
            "x-apple-health", "1bank", "ab", "x".repeat(65), "acme_bank", "acme bank", "",
        )) {
            assertFalse("accepted \"$bad\"", AddressCheck.configure(bad))
            assertNull("an unaccepted scheme leaves none set", AddressCheck.deepLinkScheme)
        }
    }

    @Test
    fun `handle takes only links on the configured scheme and opens the progress screen for them (D2)`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        assertFalse(AddressCheck.handle(activity, Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))))
        assertFalse(AddressCheck.handle(activity, null))
        assertFalse(AddressCheck.handle(activity, Intent(Intent.ACTION_VIEW, Uri.parse("usesense-address://prompt?n=n1&code=abcDEF123456"))))
        assertFalse(AddressCheck.handle(activity, Intent(Intent.ACTION_VIEW, Uri.parse("otherbank://prompt?n=n1&code=abcDEF123456"))))
        assertNull(shadowOf(activity).nextStartedActivity)

        assertTrue(AddressCheck.handle(activity, Intent(Intent.ACTION_VIEW, Uri.parse("acmebank://prompt?n=n1&code=abcDEF123456")), "https://api.test"))
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(AddressProgressActivity::class.java.name, started.component!!.className)
        assertEquals("https://api.test", started.getStringExtra(AddressProgressActivity.EXTRA_API))

        AddressCheck.resetForTest()
        assertFalse("not configured: nothing is taken", AddressCheck.handle(activity, Intent(Intent.ACTION_VIEW, Uri.parse("acmebank://prompt?n=n1&code=abcDEF123456"))))
    }

    @Test
    fun `open does nothing without a token`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        assertFalse(AddressCheck.open(activity))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `a second open with a callback resolves the first one instead of dropping it`() {
        AddressStore.boxOverride = FakeBox()
        try {
            AddressStore(app).saveToken(AddressToken("obs_t", "win_1", null, System.currentTimeMillis() + 3_600_000, "https://api.test"))
            val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
            val first = ArrayList<ObservationStatus?>()
            val second = ArrayList<ObservationStatus?>()
            assertTrue(AddressCheck.open(activity) { first += it })
            assertTrue(AddressCheck.open(activity) { second += it })
            assertEquals("the superseded caller hears once, with no status (not opened for it)", listOf<ObservationStatus?>(null), first)
            assertTrue("the later one waits for its screen", second.isEmpty())
            assertTrue(AddressCheck.open(activity) { })
            assertEquals(1, second.size)
            assertEquals("the first is not told twice", 1, first.size)
        } finally {
            AddressProgressActivity.closeCallback = null
            AddressStore.boxOverride = null
        }
    }

    // ── Token store (SDK-8) ──────────────────────────────────────────────────

    @Test
    fun `the token is stored sealed, read back, and forgotten when expired or unreadable`() {
        val token = AddressToken("obs_secret_token", "win_1", "clm_1", now + 3_600_000, "https://api.test")
        store.saveToken(token)
        val raw = app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse("never in the clear", raw.contains("obs_secret_token"))
        assertEquals(token, store.token(now))

        assertNull("expired", store.token(now + 3_600_001))
        assertNull("and gone", store.token(now))

        store.saveToken(token)
        val other = AddressStore(app, object : SecretBox {
            override fun seal(plain: ByteArray) = plain
            override fun open(sealed: ByteArray): ByteArray = throw javax.crypto.AEADBadTagException()
        })
        assertNull("a key lost to a backup restore reads as no token", other.token(now))
        assertNull(store.token(now))
    }

    @Test
    fun `the exchange answer is read from token, with token_type`() {
        val obs = AddressToken.fromExchange(
            JSONObject("""{"token":"obs_1","token_type":"observation","window_id":"win_1","expires_at":"2026-12-07T22:00:00Z","attestation_tier":"none"}"""),
            "https://api.test", "win_link", null,
        )!!
        assertEquals("obs_1", obs.token)
        assertEquals(AddressToken.OBSERVATION, obs.type)
        assertTrue(obs.isObservation)
        assertEquals("win_1", obs.windowId)
        assertEquals(java.time.Instant.parse("2026-12-07T22:00:00Z").toEpochMilli(), obs.expiresAtMs)

        val adt = AddressToken.fromExchange(JSONObject("""{"token":"adt_1","token_type":"address","claim_id":"clm_1","expires_at":"2026-12-07T22:00:00Z"}"""), "x", null, null)!!
        assertEquals(AddressToken.ADDRESS, adt.type)
        assertFalse(adt.isObservation)
        assertEquals("clm_1", adt.claimId)

        assertEquals("type from the prefix when token_type is missing", AddressToken.ADDRESS, AddressToken.fromExchange(JSONObject("""{"token":"adt_2"}"""), "x", null, null)!!.type)
        assertNull("only token is read", AddressToken.fromExchange(JSONObject("""{"address_token":"obs_1","token_type":"observation"}"""), "x", null, null))
        assertNull("an unknown type", AddressToken.fromExchange(JSONObject("""{"token":"obs_1","token_type":"other"}"""), "x", null, null))
        assertNull(AddressToken.fromExchange(JSONObject("{}"), "x", null, null))
    }

    @Test
    fun `the token type survives the store`() {
        val adt = AddressToken("adt_1", null, "clm_1", 0, "https://api.test", AddressToken.ADDRESS)
        assertEquals(adt, AddressToken.fromJson(adt.toJson()))
        assertEquals("an older stored token reads as an observation token", AddressToken.OBSERVATION, AddressToken.fromJson(JSONObject("""{"token":"obs_1"}"""))!!.type)
    }

    @Test
    fun `the exchange binding is a stable id of 8 to 128 safe characters`() {
        val id = store.bindingId()
        assertTrue(Regex("^[A-Za-z0-9._:-]{8,128}$").matches(id))
        assertEquals(id, AddressStore(app, FakeBox()).bindingId())
    }

    @Test
    fun `the binding id is kept out of Auto Backup, in noBackupFilesDir, and an old backed-up one is dropped (A10)`() {
        val prefs = app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("binding", "android:restored-from-another-phone").commit()
        val id = store.bindingId()
        assertFalse("not the id restored from a backup", id == "android:restored-from-another-phone")
        assertFalse("nothing in the backed-up preferences", prefs.contains("binding"))
        assertTrue(prefs.all.values.none { it == id })
        val file = java.io.File(app.noBackupFilesDir, AddressStore.BINDING_FILE)
        assertEquals(id, file.readText())
        assertEquals(id, AddressStore(app, FakeBox()).bindingId())
        store.clearAll()
        assertFalse("cleared with the module", file.exists())
        assertFalse(id == store.bindingId())
    }

    // ── Client (API-20, 16.4) ────────────────────────────────────────────────

    @Test
    fun `the exchange sends exactly the code, binding and scheme with no credential, and progress sends the token as a bearer`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"token":"obs_1","token_type":"observation","window_id":"win_1"}"""))
        server.enqueue(MockResponse().setBody("""{"window_id":"win_1","units":{"confirmed":1,"needed":3}}"""))
        server.enqueue(MockResponse().setResponseCode(410).setBody("""{"error":"gone","code":"code_invalid"}"""))
        server.start()
        try {
            val client = AddressClient(server.url("/").toString())
            client.exchange("abcDEF123456", "android:binding-1", "acmebank")
            val ex = server.takeRequest()
            assertEquals("POST", ex.method)
            assertEquals("/v1/address/tokens/exchange", ex.path)
            assertNull(ex.getHeader("Authorization"))
            assertEquals("""{"code":"abcDEF123456","binding":"android:binding-1","scheme":"acmebank"}""", ex.body.readUtf8())

            client.progress(AddressToken("obs_1", "win_1", null, 0, ""))
            val pr = server.takeRequest()
            assertEquals("/v1/address/windows/win_1/progress", pr.path)
            assertEquals("Bearer obs_1", pr.getHeader("Authorization"))

            try {
                client.exchange("abcDEF123456", "android:binding-1", "acmebank")
                fail()
            } catch (e: FlowError) {
                assertEquals(FlowError.Code.TOKEN_EXPIRED, e.code)
                assertEquals("code_invalid", e.serverCode)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a check-in out of a run uses the window's routes with the observation token`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"session_id":"ses_1"}"""))
        server.enqueue(MockResponse().setBody("""{"result":"counted","unit_date":"2026-12-01","message_key":"check_in.counted"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.start()
        try {
            val client = AddressClient(server.url("/").toString())
            val token = AddressToken("obs_1", "win_1", null, 0, "")
            assertEquals("ses_1", client.checkInInitSession(token).getString("session_id"))
            val init = server.takeRequest()
            assertEquals("POST", init.method)
            assertEquals("/v1/address/windows/win_1/check-ins/init-session", init.path)
            assertEquals("Bearer obs_1", init.getHeader("Authorization"))
            assertEquals("""{"purpose":"check_in"}""", init.body.readUtf8())

            val burst = com.usesense.sdk.flows.HaaBurst.encode("b_1", emptyList())
            val answer = client.submitCheckIn(token, burst, "ses_1")
            val sub = server.takeRequest()
            assertEquals("/v1/address/windows/win_1/check-ins", sub.path)
            assertEquals("Bearer obs_1", sub.getHeader("Authorization"))
            assertEquals("""{"burst":{"burst_id":"b_1","readings":[]},"session_id":"ses_1"}""", sub.body.readUtf8())
            assertEquals("counted", com.usesense.sdk.flows.CheckInCapture.decodeResult(answer)!!.result)

            client.consent(token, "address.check_in", "granted", "v1", "en-NG", "address_progress.check_in")
            val c = server.takeRequest()
            assertEquals("POST", c.method)
            assertEquals("/v1/address/windows/win_1/consents", c.path)
            assertEquals("Bearer obs_1", c.getHeader("Authorization"))
            assertEquals(
                "the in-run consent body, screen_id included (PR-3)",
                """{"purpose":"address.check_in","action":"granted","text_version":"v1","locale":"en-NG","screen_id":"address_progress.check_in"}""",
                c.body.readUtf8(),
            )
        } finally {
            server.shutdown()
        }
    }

    // ── Progress (16.4) ──────────────────────────────────────────────────────

    @Test
    fun `progress decodes the engine's view and says it in words`() {
        val p = ProgressView.decode(
            JSONObject(
                """{"window_id":"w","profile":"home","route":"passive","state":"observing","units":{"confirmed":2,"needed":3},
                "days":[{"date":"2026-12-01","state":"confirmed","first_inside":"22:10","last_inside":"06:40","observations":31},
                        {"date":"2026-12-02","state":"missed","reason":"no_readings"}],
                "ends_at":"2026-12-06T22:00:00Z","extended":false,"health":{"state":"degraded","last_reading_at":null,"fix":null},
                "next_action":{"kind":"check_in","opens_at":"2026-12-03T18:00:00Z","closes_at":"2026-12-03T21:00:00Z","available_now":false},
                "headline_key":"progress.home.2_of_3"}""",
            ),
        )
        assertEquals(2, p.days.size)
        assertEquals(31, p.days[0].observations)
        assertEquals("no_readings", p.days[1].reason)
        assertEquals("check_in", p.nextAction)
        assertEquals("2 of 3 nights confirmed. Ends Sunday.", p.headline(java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.UK))
        assertEquals(true, p.healthText()!!.second)
        assertEquals("2 of 3 trading days confirmed. The check has ended.", p.copy(profile = "shop", state = "ended").headline())
    }

    // ── Notifications (SDK-37, NT-FIRST-EVENING) ─────────────────────────────

    @Test
    fun `NT-FIRST-EVENING is timed on the device, 18 30 Place time for a home and 07 30 for a shop`() {
        val lagos = LocalPrompt.firstEveningAt("2026-12-01", "Africa/Lagos", "home", now)
        assertEquals(java.time.Instant.parse("2026-12-01T17:30:00Z").toEpochMilli(), lagos)
        val shop = LocalPrompt.firstEveningAt("2026-12-01", "Africa/Lagos", "shop", now)
        assertEquals(java.time.Instant.parse("2026-12-01T06:30:00Z").toEpochMilli(), shop)
        assertNull("already past", LocalPrompt.firstEveningAt("2025-11-01", "Africa/Lagos", "home", now))

        val prompts = LocalPrompt.decodeList(
            JSONObject(
                """{"timezone":"Africa/Lagos","profile":"home","first_period_date":"2026-12-01","notifications":[
                  {"template":"NT-FIRST-EVENING","id":"n1","title":"Tonight is night 1","body":"Keep your phone on.","actions":[{"id":"open_progress","label":"Open"}]},
                  {"notification_id":"n2","template":"NT-CHECKIN-SLOT","title":"Check in now","body":"It takes 10 seconds.","expires_at":"2026-12-03T21:00:00Z"},
                  {"notification_id":"n3","template":"NT-X","title":""}]}""",
            ),
            now,
        )
        assertEquals(listOf("n1", "n2"), prompts.map { it.id })
        assertEquals(lagos, prompts[0].dueAtMs)
        assertEquals("open_progress", prompts[0].action)
        assertEquals(0L, prompts[1].dueAtMs)
    }

    @Test
    fun `a future prompt is set as an alarm and remembered, a due one is shown, an expired one dropped`() {
        val future = LocalPrompt("n1", "NT-FIRST-EVENING", "Tonight is night 1", "Keep your phone on.", now + 60_000, 0, "open_progress")
        val expired = LocalPrompt("n3", "NT-X", "Old", "Old", 0, now - 1, null)
        assertEquals(AddressNotifications.Plan.SCHEDULE, AddressNotifications.plan(future, now))
        assertEquals(AddressNotifications.Plan.DROP, AddressNotifications.plan(expired, now))
        assertEquals(AddressNotifications.Plan.SHOW_NOW, AddressNotifications.plan(future, now + 60_000))

        AddressNotifications.schedule(app, store, listOf(future, expired), now)
        val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms
        assertEquals(1, alarms.size)
        assertEquals(now + 60_000, alarms.single().triggerAtTime)
        assertEquals(listOf("n1"), store.scheduled().map { it.id })

        AddressNotifications.cancelAll(app, store)
        assertTrue(shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.isEmpty())
        assertTrue(store.scheduled().isEmpty())
    }

    @Test
    fun `nothing is posted unless the host declares POST_NOTIFICATIONS and the person allowed it`() {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val due = LocalPrompt("n2", "NT-CHECKIN-SLOT", "Check in now", "It takes 10 seconds.", 0, 0, "check_in")

        AddressNotifications.show(app, due)
        assertTrue("not declared: the SDK does not declare it", shadowOf(nm).allNotifications.isEmpty())

        declare(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(AddressNotifications.canAsk(app))
        AddressNotifications.show(app, due)
        assertTrue("declared, not granted", shadowOf(nm).allNotifications.isEmpty())

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AddressNotifications.show(app, due)
        val posted = shadowOf(nm).allNotifications.single()
        assertEquals("Check in now", posted.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertNotNull(posted.contentIntent)
        assertEquals(AddressNotifications.CHANNEL, posted.channelId)
    }

    @Test
    fun `the module posts under its own tag and clearing it leaves the host app's notifications alone (A1)`() {
        declare(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(android.app.NotificationChannel("host", "Host", NotificationManager.IMPORTANCE_DEFAULT))
        val prompt = LocalPrompt("n2", "NT-CHECKIN-SLOT", "Check in now", "It takes 10 seconds.", 0, 0, "check_in")
        // The host app's own notification, untagged, with the very id the prompt would use.
        val host = android.app.Notification.Builder(app, "host").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Your order shipped").build()
        nm.notify(prompt.id.hashCode(), host)

        AddressNotifications.show(app, prompt)
        val both = shadowOf(nm).activeNotifications
        assertEquals("the prompt did not replace the host's notification", 2, both.size)
        assertEquals(AddressNotifications.TAG, both.single { it.notification.channelId == AddressNotifications.CHANNEL }.tag)

        AddressNotifications.cancelAll(app, store)
        val left = shadowOf(nm).activeNotifications
        assertEquals(1, left.size)
        assertEquals("Your order shipped", left.single().notification.extras.getString(android.app.Notification.EXTRA_TITLE))
    }

    // ── One token per window (A3) ───────────────────────────────────────────

    @Test
    fun `a token is kept per window, and a second window's token does not replace the first's (A3)`() {
        store.saveToken(AddressToken("obs_a", "win_a", null, 0, "https://api"))
        store.saveToken(AddressToken("obs_b", "win_b", null, 0, "https://api"))
        assertEquals("the last saved is shown", "obs_b", store.token()!!.token)
        assertEquals("obs_a", store.tokenFor("win_a")!!.token)
        store.setCurrent("win_a")
        assertEquals("obs_a", AddressStore(app, FakeBox()).token()!!.token)
        store.saveToken(AddressToken("obs_a2", "win_a", null, 0, "https://api"))
        assertEquals("the same window's token is replaced", "obs_a2", store.tokenFor("win_a")!!.token)
        assertEquals(2, store.tokens().size)
        store.clearToken("win_a")
        assertNull(store.tokenFor("win_a"))
        assertEquals("the one left is shown", "obs_b", store.token()!!.token)
        store.saveToken(AddressToken("adt_1", null, "clm_1", 0, "https://api", AddressToken.ADDRESS))
        assertEquals("a claim token is never a window token", 1, store.tokens().size)
        assertFalse("sealed", app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).all.values.any { it.toString().contains("obs_b") })
    }

    @Test
    fun `a single token kept by an earlier build is read as its window's token`() {
        val legacy = AddressToken("obs_old", "win_0", null, 0, "https://api").toJson().toString().toByteArray(Charsets.UTF_8)
        app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).edit()
            .putString("token", android.util.Base64.encodeToString(FakeBox().seal(legacy), android.util.Base64.NO_WRAP)).commit()
        assertEquals("obs_old", store.token()!!.token)
        assertEquals("obs_old", store.tokenFor("win_0")!!.token)
        assertFalse(app.getSharedPreferences(AddressStore.PREFS, Context.MODE_PRIVATE).contains("token"))
    }

    // ── Reminders: synced, quiet hours, window still running (A4) ──────────

    @Test
    fun `the window's waiting prompts decode from the prompts answer, tied to the window (A4)`() {
        val body = JSONObject(
            """{"prompts":[{"notification_id":"ntf_1","template":"NT-CHECKIN-SLOT","title":"Check in now","body":"b",
                "actions":[{"id":"check_in","label":"Check in"}],"expires_at":"2099-01-01T00:00:00Z"}]}""",
        )
        val p = LocalPrompt.decodeList(body, now, "win_1").single()
        assertEquals("ntf_1", p.id)
        assertEquals("win_1", p.windowId)
        assertEquals("check_in", p.action)
        assertEquals(AddressNotifications.Plan.SHOW_NOW, AddressNotifications.plan(p, now))
        assertEquals("win_1", LocalPrompt.fromStored(p.toJson())!!.windowId)
    }

    @Test
    fun `a prompt's time_zone from the server sets its quiet hours, and only its absence falls back to the phone's zone`() {
        val before = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Africa/Lagos"))
        try {
            // Contract, "Local prompts: the Place's time zone": exactly these fields.
            val body = JSONObject(
                """{"prompts":[{"notification_id":"ntf_1","template":"NT-CHECKIN-SLOT","title":"t","body":"b",
                    "actions":[{"id":"check_in","label":"Check in"}],"expires_at":"2099-01-01T00:00:00Z","time_zone":"America/New_York"}]}""",
            )
            val p = LocalPrompt.decodeList(body, now, "win_1").single()
            assertEquals("America/New_York", p.timeZone)
            assertEquals("survives the store", "America/New_York", LocalPrompt.fromStored(p.toJson())!!.timeZone)
            // 23:00 in Lagos is 17:00 in New York: not quiet at the Place.
            val at = java.time.ZonedDateTime.of(2026, 12, 2, 23, 0, 0, 0, java.time.ZoneId.of("Africa/Lagos")).toInstant().toEpochMilli()
            assertNull(AddressNotifications.quietUntil(p, at))
            // No time_zone: the phone's zone (Lagos), where 23:00 is quiet.
            assertNotNull(AddressNotifications.quietUntil(p.copy(timeZone = null), at))
            // An unknown zone name is treated as absent.
            assertNotNull(AddressNotifications.quietUntil(p.copy(timeZone = "Not/AZone"), at))
        } finally {
            java.util.TimeZone.setDefault(before)
        }
    }

    private val lagos = java.time.ZoneId.of("Africa/Lagos")
    private fun lagosAt(h: Int, m: Int = 0) = java.time.ZonedDateTime.of(2026, 12, 2, h, m, 0, 0, lagos).toInstant().toEpochMilli()

    @Test
    fun `NT-4 quiet hours run from 21 00 to 07 00 Place time, and the unannounced check-in is exempt (A4)`() {
        val p = LocalPrompt("n", "NT-FIRST-EVENING", "t", "b", 0, 0, null, "win_1", "Africa/Lagos")
        assertNull(AddressNotifications.quietUntil(p, lagosAt(18, 30)))
        assertNull(AddressNotifications.quietUntil(p, lagosAt(20, 59)))
        val nextMorning = java.time.ZonedDateTime.of(2026, 12, 3, 7, 0, 0, 0, lagos).toInstant().toEpochMilli()
        assertEquals(nextMorning, AddressNotifications.quietUntil(p, lagosAt(21, 0)))
        assertEquals(nextMorning, AddressNotifications.quietUntil(p, lagosAt(23, 45)))
        assertEquals(lagosAt(7), AddressNotifications.quietUntil(p, lagosAt(3, 10)))
        assertNull(AddressNotifications.quietUntil(p, lagosAt(7)))
        assertNull(AddressNotifications.quietUntil(p.copy(template = "NT-UNANNOUNCED"), lagosAt(23)))
    }

    @Test
    fun `a due reminder is shown only while its window runs, held through the quiet hours, dropped if it would lapse (A4)`() {
        store.saveToken(AddressToken("obs_1", "win_1", null, 0, "https://api"))
        val p = LocalPrompt("n", "NT-CHECKIN-SLOT", "t", "b", 0, 0, null, "win_1", "Africa/Lagos")
        assertEquals(AddressNotifications.Fire.Show, AddressNotifications.onDue(p, store, lagosAt(19)))
        assertEquals(AddressNotifications.Fire.Hold(lagosAt(7)), AddressNotifications.onDue(p, store, lagosAt(2)))
        assertEquals(AddressNotifications.Fire.Drop, AddressNotifications.onDue(p.copy(expiresAtMs = lagosAt(5)), store, lagosAt(2)))
        assertEquals("another window's token is not this one's", AddressNotifications.Fire.Drop, AddressNotifications.onDue(p.copy(windowId = "win_2"), store, lagosAt(19)))
        store.markEnded("win_1")
        assertEquals("ended", AddressNotifications.Fire.Drop, AddressNotifications.onDue(p, store, lagosAt(19)))
    }

    @Test
    fun `the alarm posts nothing for an ended window and holds a quiet-hours reminder until 07 00 (A4)`() {
        declare(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AddressStore.boxOverride = FakeBox()
        try {
            val s = AddressStore(app)
            s.saveToken(AddressToken("obs_1", "win_1", null, 0, "https://api"))
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val p = LocalPrompt("n1", "NT-FIRST-EVENING", "Tonight is night 1", "b", lagosAt(18, 30), 0, "open_progress", "win_1", "Africa/Lagos")
            fun fire(at: Long) {
                AddressNotificationReceiver.clock = { at }
                val i = Intent(app, AddressNotificationReceiver::class.java).putExtra("usesense.address.prompt_id", "n1")
                AddressNotificationReceiver().onReceive(app, i)
            }
            s.saveScheduled(listOf(p))
            fire(lagosAt(22))
            assertTrue("quiet hours: nothing shown", shadowOf(nm).allNotifications.isEmpty())
            assertEquals("held until 07:00", listOf(java.time.ZonedDateTime.of(2026, 12, 3, 7, 0, 0, 0, lagos).toInstant().toEpochMilli()), s.scheduled().map { it.dueAtMs })

            s.saveScheduled(listOf(p))
            s.markEnded("win_1")
            fire(lagosAt(18, 31))
            assertTrue("ended window: nothing shown", shadowOf(nm).allNotifications.isEmpty())
            assertTrue(s.scheduled().isEmpty())
        } finally {
            AddressNotificationReceiver.clock = { System.currentTimeMillis() }
            AddressStore.boxOverride = null
        }
    }

    @Test
    fun `ending one window cancels its reminders only (A4)`() {
        val a = LocalPrompt("na", "NT-X", "A", "b", now + 60_000, 0, null, "win_a")
        val b = LocalPrompt("nb", "NT-X", "B", "b", now + 60_000, 0, null, "win_b")
        AddressNotifications.schedule(app, store, listOf(a, b), now)
        AddressNotifications.cancelWindow(app, store, "win_a")
        assertEquals(listOf("nb"), store.scheduled().map { it.id })
        assertEquals(1, shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.size)
    }

    @Test
    fun `the SDK manifest declares no notification or location permission`() {
        val info = app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
        val declared = info.requestedPermissions.orEmpty().toList()
        assertTrue("the check reads the SDK's own manifest", declared.contains(Manifest.permission.CAMERA))
        // Play review (B1): no app inherits a location, notification or other observation permission from the
        // SDK. A host that observes declares them itself (docs/address-observation.md).
        for (p in listOf(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION, Manifest.permission.ACTIVITY_RECOGNITION,
            "com.google.android.gms.permission.ACTIVITY_RECOGNITION", Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_WIFI_STATE, Manifest.permission.CHANGE_WIFI_STATE,
            // No phone-state permission: the SIM block needs none (SDK-25).
            Manifest.permission.READ_PHONE_STATE,
        )) assertFalse(p, declared.contains(p))
    }

    @Test
    fun `the core manifest declares only what the non-address features need, and the module declares no permission`() {
        // The merged manifest above also carries what libraries add (WorkManager declares RECEIVE_BOOT_COMPLETED
        // for its own rescheduling); this pins the SDK's own source manifest.
        fun declared(path: String): Set<String> {
            val xml = java.io.File(path).readText()
            return Regex("<uses-permission\\s+android:name=\"([^\"]+)\"").findAll(xml).map { it.groupValues[1] }.toSet()
        }
        // The core SDK (tests run in sdk-address/): what it needed before Human at Address.
        assertEquals(
            setOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE),
            declared("../sdk/src/main/AndroidManifest.xml"),
        )
        // The address module declares none: the host app opts in to each.
        assertEquals(emptySet<String>(), declared("src/main/AndroidManifest.xml"))
        // And the core carries no address component.
        val core = java.io.File("../sdk/src/main/AndroidManifest.xml").readText()
        for (name in listOf("AddressProgressActivity", "ObservationSetupActivity", "ObservationBootReceiver", "UseSenseFileProvider", "IMAGE_CAPTURE")) {
            assertFalse("$name is not in the core manifest", core.contains(name))
        }
    }
}
