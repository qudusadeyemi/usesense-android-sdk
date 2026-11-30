package com.usesense.sdk.address

import android.app.Activity
import android.content.Context
import android.content.Intent

/**
 * The address module, first cut (HaA spec 8.3, 8.10, 8.11): the address
 * token held encrypted on the device, the progress screen, local
 * notifications for the window, and the reminder deep link. No background
 * location is collected.
 *
 * Deep links use the organisation's own scheme (`deep_link_scheme`, set in
 * the dashboard), never a scheme shared between apps. The host app registers
 * that scheme in an intent filter on one of its activities, gives the same
 * value to [configure], and passes each intent to [handle]. See README,
 * "Address prompts".
 */
object UseSenseAddress {

    @Volatile private var scheme: String? = null

    /**
     * Sets the deep link scheme of your organisation's reminder links
     * (`addressDeepLinkScheme`: the `deep_link_scheme` set in the
     * dashboard), for example in `Application.onCreate`. [handle] takes only
     * links on this scheme. Surrounding spaces are trimmed and letters
     * lowercased (schemes are case-insensitive), so `"AcmeBank"` sets
     * `acmebank`. A scheme the server would refuse (not 3 to 64 of `a-z`,
     * `0-9`, `+`, `.`, `-` starting with a letter, or a shared or reserved
     * one such as `http`, `usesense-address` or `usesense-...`) is not set:
     * this never throws; it returns false and logs why, and [handle] then
     * takes no link.
     *
     * @return true when the scheme was set.
     */
    @JvmStatic
    fun configure(addressDeepLinkScheme: String): Boolean {
        val normalised = addressDeepLinkScheme.trim().lowercase(java.util.Locale.ROOT)
        if (!AddressScheme.valid(normalised)) {
            runCatching { android.util.Log.w("UseSenseAddress", "addressDeepLinkScheme \"$addressDeepLinkScheme\" is not a scheme the server accepts; reminder links are not handled") }
            scheme = null
            return false
        }
        scheme = normalised
        return true
    }

    /** The configured scheme, or null when [configure] has not been called. */
    internal val deepLinkScheme: String? get() = scheme

    /** Tests only. */
    internal fun resetForTest() {
        scheme = null
    }

    /**
     * Opens the progress screen for a `<your scheme>://prompt` link,
     * swapping its one-time code for the address token first. Returns false,
     * and does nothing, for any other intent (and for every intent until
     * [configure] has set the scheme), so it can be called on every intent
     * an activity receives.
     *
     * @param apiBaseUrl the API the run used; the default is production.
     */
    @JvmStatic
    @JvmOverloads
    fun handle(activity: Activity, intent: Intent?, apiBaseUrl: String = AddressDefaults.API_BASE_URL): Boolean {
        val uri = intent?.data ?: return false
        AddressDeepLink.parse(uri, scheme) ?: return false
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
     * Forgets everything the module holds on this device: the tokens, the
     * scheduled reminders and the notifications it showed. It does not stop
     * the check on the server; the person does that from the progress screen.
     */
    @JvmStatic
    fun clear(context: Context) {
        val store = AddressStore(context)
        AddressNotifications.cancelAll(context, store)
        store.clearAll()
    }
}
