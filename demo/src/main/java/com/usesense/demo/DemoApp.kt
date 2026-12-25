package com.usesense.demo

import android.app.Application
import com.usesense.sdk.address.AddressCheck

/**
 * Human at Address: configured at process start, as a customer app would,
 * so a background relaunch finds the module. "senseexample" is the deep-link
 * scheme the UseSense organisation set in Sense (the iOS example uses it too).
 */
class DemoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AddressCheck.configure(this, "senseexample")
        DemoPush.init(this)
    }
}
