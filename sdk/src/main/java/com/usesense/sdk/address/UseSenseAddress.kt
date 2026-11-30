package com.usesense.sdk.address

import android.app.Activity
import android.content.Context
import android.content.Intent

/**
 * The address module, first cut (HaA spec 8.3, 8.10, 8.11): the address
 * token held encrypted on the device, the progress screen, local
 * notifications for the window, and the `usesense-address://prompt` deep
 * link. No background location is collected.
 *
 * Deep links: the SDK does not register the `usesense-address` scheme (two
 * apps with the SDK would then both claim it). An app that relays address
 * prompts adds an intent filter for it to one of its own activities and
 * passes the intent to [handle]. See README, "Address prompts".
 */
object UseSenseAddress {

    /**
     * Opens the progress screen for a `usesense-address://prompt` link,
     * swapping its one-time code for the address token first. Returns false,
     * and does nothing, for any other intent, so it can be called on every
     * intent an activity receives.
     *
     * @param apiBaseUrl the API the run used; the default is production.
     */
    @JvmStatic
    @JvmOverloads
    fun handle(activity: Activity, intent: Intent?, apiBaseUrl: String = AddressDefaults.API_BASE_URL): Boolean {
        val uri = intent?.data ?: return false
        AddressDeepLink.parse(uri) ?: return false
        activity.startActivity(
            Intent(activity, AddressProgressActivity::class.java)
                .putExtra(AddressProgressActivity.EXTRA_LINK, uri.toString())
                .putExtra(AddressProgressActivity.EXTRA_API, apiBaseUrl),
        )
        return true
    }

    /**
     * Opens the progress screen when an address check is running on this
     * device. Returns false, and does nothing, when the module holds no token.
     */
    @JvmStatic
    fun open(activity: Activity): Boolean {
        val store = AddressStore(activity)
        if (store.token() == null) return false
        AddressNotifications.reschedule(activity, store)
        activity.startActivity(Intent(activity, AddressProgressActivity::class.java))
        return true
    }

    /** True when an address check is running on this device (a token is held). */
    @JvmStatic
    fun isActive(context: Context): Boolean = AddressStore(context).token() != null

    /**
     * Forgets everything the module holds on this device: the token, the
     * scheduled reminders and the notifications shown. It does not stop the
     * check on the server; the person does that from the progress screen.
     */
    @JvmStatic
    fun clear(context: Context) {
        val store = AddressStore(context)
        AddressNotifications.cancelAll(context, store)
        store.clearAll()
    }
}
