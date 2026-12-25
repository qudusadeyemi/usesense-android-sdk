package com.usesense.demo

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.usesense.sdk.address.AddressCheck
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID

/**
 * Push for the demo app. Two ways in, both optional:
 * - hosted push: Sense sends with the Firebase service account in the
 *   organisation's Settings (AddressCheck.setPushToken);
 * - the test relay (functions/address-test-relay), standing in for a customer
 *   backend that receives address.capture_prompt_due and pushes the prompt
 *   itself. Each run registers this phone under its ref.
 *
 * Firebase is set up from local.properties (demo.firebase.appId, projectId,
 * apiKey, senderId), not google-services.json, so the demo still builds
 * without a Firebase project. Without them there is no push token.
 */
object DemoPush {
    private const val TAG = "DemoPush"
    private const val PREFS = "demo_push"
    const val EXTRA_RELAY_LINK = "relay_deep_link"
    const val PRODUCTION_RELAY = "https://tzfsrqsjgxcpsxypxjof.supabase.co/functions/v1/address-test-relay"
    const val STAGING_RELAY = "https://emtkzbuqiiafxiacsert.supabase.co/functions/v1/address-test-relay"

    fun init(context: Context) {
        if (BuildConfig.FIREBASE_APP_ID.isBlank()) return
        val options = FirebaseOptions.Builder()
            .setApplicationId(BuildConfig.FIREBASE_APP_ID)
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
            .setApiKey(BuildConfig.FIREBASE_API_KEY)
            .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
            .build()
        runCatching { if (FirebaseApp.getApps(context).isEmpty()) FirebaseApp.initializeApp(context, options) }
            .onFailure { Log.w(TAG, "Firebase not set up: ${it.message}"); return }
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { onToken(context, it) }
            .addOnFailureListener { Log.w(TAG, "no push token: ${it.message}") }
    }

    fun onToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("token", token).apply()
        AddressCheck.setPushToken(context, token)
    }

    fun token(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", null)

    /** The run's subject ref: random, so no other phone can claim its prompts at the relay. */
    fun newRunRef(): String = "android-demo-" + UUID.randomUUID().toString().replace("-", "").take(20)

    /** Registers this phone with the test relay for the run's ref. Quiet on failure; call off the main thread. */
    fun registerWithRelay(context: Context, ref: String, environment: String, staging: Boolean) {
        val token = token(context) ?: return
        val body = JSONObject().put("external_ref", ref).put("platform", "android").put("token", token).put("environment", environment)
        runCatching {
            OkHttpClient().newCall(
                Request.Builder().url("${if (staging) STAGING_RELAY else PRODUCTION_RELAY}/devices")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build(),
            ).execute().use { Log.i(TAG, "relay registration: HTTP ${it.code}") }
        }.onFailure { Log.w(TAG, "relay registration failed: ${it.message}") }
    }

    /** A relay push that arrived while the demo is open: shown, and its tap opens the deep link. */
    fun showRelay(context: Context, data: Map<String, String>, title: String?, body: String?): Boolean {
        val link = data["relay_deep_link"] ?: return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return true
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("demo_relay") == null) {
            nm.createNotificationChannel(NotificationChannel("demo_relay", "Address prompts (test relay)", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = Intent(context, DemoActivity::class.java).putExtra(EXTRA_RELAY_LINK, link)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(context, link.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, "demo_relay")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title ?: "Address check")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(link.hashCode(), n) }
        return true
    }
}

/** Receives FCM tokens and foreground messages for the demo. */
class DemoMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = DemoPush.onToken(applicationContext, token)

    override fun onMessageReceived(message: RemoteMessage) {
        val title = message.notification?.title
        val body = message.notification?.body
        if (AddressCheck.showPush(applicationContext, message.data, title, body)) return
        DemoPush.showRelay(applicationContext, message.data, title, body)
    }
}
