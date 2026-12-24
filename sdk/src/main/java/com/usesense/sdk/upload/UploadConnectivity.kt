package com.usesense.sdk.upload

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.usesense.sdk.InternalUseSenseApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the device can reach the internet (SPEC section 2, "paused").
 * Injectable so the queue's offline pause and resume are testable.
 */
@InternalUseSenseApi
interface UploadConnectivity {
    val online: StateFlow<Boolean>

    companion object {
        /** Never offline: for tests and for code with no Context. */
        val ALWAYS_ONLINE: UploadConnectivity = object : UploadConnectivity {
            override val online: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
        }

        @Volatile private var shared: AndroidUploadConnectivity? = null

        /** One process-wide monitor (a single NetworkCallback for every queue). */
        @JvmStatic
        fun of(context: Context): UploadConnectivity =
            shared ?: synchronized(this) {
                shared ?: runCatching { AndroidUploadConnectivity(context.applicationContext) }.getOrNull()
                    ?.also { shared = it }
            } ?: ALWAYS_ONLINE
    }
}

/** A connectivity a test drives by hand. */
@InternalUseSenseApi
class ManualUploadConnectivity(initial: Boolean = true) : UploadConnectivity {
    private val state = MutableStateFlow(initial)
    override val online: StateFlow<Boolean> = state.asStateFlow()
    fun set(online: Boolean) {
        state.value = online
    }
}

/**
 * ConnectivityManager's default-network callback. Starts online when the
 * state cannot be read: a wrong "offline" would hold every upload, a wrong
 * "online" only costs a failed send that the queue retries.
 */
internal class AndroidUploadConnectivity(context: Context) : UploadConnectivity {
    private val state = MutableStateFlow(true)
    override val online: StateFlow<Boolean> = state.asStateFlow()

    init {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        state.value = runCatching {
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(true)
        cm.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    state.value = true
                }

                override fun onLost(network: Network) {
                    state.value = false
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    state.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
            },
        )
    }
}
