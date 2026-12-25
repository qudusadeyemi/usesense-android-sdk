# Address observation on Android (Human at Address, Phase 2)

Background observation confirms over a few nights that a person lives (or trades) at the address they gave, with no
foreground action. The phone takes a few location readings an hour inside a nightly window, plus the Wi-Fi and
mobile networks it can see (hashed on the phone), and uploads them in small batches. Where background location is
not allowed, the check falls back to check-ins.

This page is the integration kit for an app that embeds the SDK (spec 8.11, 8.12): the host code, the manifest, and
the Play Console material your store listing needs.

## 1. Host code

Observation is part of the optional module `ai.usesense:sdk-address` (Human at Address), at the same version as the
SDK:

```kotlin
dependencies {
    implementation("ai.usesense:sdk:<version>")
    implementation("ai.usesense:sdk-address:<version>")
}
```

Call `configure` once in `Application.onCreate`: it registers the module with the Flow runner (as `register()`
does), so the runner announces the address capabilities, and lets the module's receivers and work run after a cold
start or a reboot. It never throws and does nothing when no address check runs on the phone.

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AddressCheck.configure(this)                  // or configure(this, "yourscheme") for reminder links
    }
}
```

The rest of the API:

```kotlin
AddressCheck.status(context): ObservationStatus?      // window id, route, health, units, next action, notWorkingReason (no network call)
AddressCheck.open(activity) { status -> ... }         // the progress screen; check-in and door capture start from it
AddressCheck.handleNotification(intent): Boolean      // a tap on one of the module's notifications, routed by your app
AddressCheck.stop(context)                            // the person or your app stops the check (returns at once)
AddressCheck.register()                               // registration only, when you do not call configure
```

`AddressCheck` was called `UseSenseAddress` in the previews, and its callback `UseSenseAddressCallback` (now
`AddressCheckCallback`); the names match iOS.

The Phase 1 calls (`configure(scheme)`, `handle(activity, intent)`, `open(activity)`, `isActive`, `clear`) are
unchanged.

A Flow run with an observation step hands back `FlowRunResult(state = PENDING, outcome = null)` with
`pendingReason == FlowRunResult.AWAITING_OBSERVATION` once setup is done. The decision arrives later by webhook;
your app decides what the person can do meanwhile.

## 2. Manifest

Neither the SDK's manifest nor the address module's declares a location, notification or other observation
permission, so an app that embeds them without using address observation inherits none of them (and Play asks it for no background location
declaration). An app that uses observation opts in by declaring them in its own `AndroidManifest.xml`:

```xml
<!-- Foreground location, as for any Flow location step -->
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<!-- Address observation (Human at Address): required -->
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
<!-- Optional: still or moving, to take fewer readings -->
<uses-permission android:name="android.permission.ACTIVITY_RECOGNITION" />
<uses-permission android:name="com.google.android.gms.permission.ACTIVITY_RECOGNITION" android:maxSdkVersion="28" />
<!-- Optional: reminders and "your check is not working" messages -->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<!-- Optional: register the geofence and wake-ups again after a reboot -->
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
<!-- Recommended: keeps the check running overnight (a silent notification while it collects) -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<!-- Optional: nearby access points (BSSID and signal only, never names) and a scan at most every 30 minutes -->
<uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
<uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
```

| Permission | Why | Without it |
| --- | --- | --- |
| `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION` | Readings while the app is closed | The SDK does not announce `residency_observation_v1`; the server sends the check-in route |
| `ACTIVITY_RECOGNITION` (and the Play services one up to Android 9) | Still or moving, to take fewer readings. Optional for the person | No `activity_v1`; the still cadence is used |
| `POST_NOTIFICATIONS` | Reminders and health messages (Android 13 and later). Optional for the person | No notifications on Android 13 and later |
| `RECEIVE_BOOT_COMPLETED` | Registering again right after a reboot | The 15-minute job registers again at its next run (WorkManager declares this permission itself, so most apps already have it) |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | Nearby access points, hashed on the phone | No `radio_wifi_v1`; no Wi-Fi in the readings |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION` | A location foreground service while a passive check collects, so Doze, app standby and battery savers do not delay or drop the night's readings. It shows a silent, low-importance notification ("Checking your address") and takes a reading every 30 minutes inside the daily period. It stops when the check ends. On Play, declare the `location` foreground service type and explain that the app checks the person's home address over a few nights | Readings depend on fused updates, the 15-minute job and the wake push, which Doze and battery savers can delay |

The runner announces each capability only when the module is registered and your manifest declares what it needs: `residency_observation_v1` needs
both `ACCESS_FINE_LOCATION` and `ACCESS_BACKGROUND_LOCATION`, `activity_v1` needs `ACTIVITY_RECOGNITION`, and
`radio_wifi_v1` needs `ACCESS_WIFI_STATE`. The module's receivers and its setup screen are in the merged manifest
of an app that adds the module (and only then); none is exported, and they do nothing in an app that does not observe.

The module declares no service. It never starts a foreground service and never requests continuous background
location: wake-ups come from a geofence, batched fused location updates, Activity Recognition transitions and a
15-minute WorkManager job.

### Apps that do not use observation

If you verify no addresses at all, leave `ai.usesense:sdk-address` out: none of this is in your app. Otherwise,
nothing to do. Earlier previews of this SDK merged the observation permissions and asked apps that do not observe
to remove them with `tools:node="remove"`; those lines can stay or go. Keep `POST_NOTIFICATIONS` declared if you use
check-in reminders.

### Readiness

Until Google approves your app's background location declaration, the server offers only check-ins to it. After
approval, mark the app id `background_ready` in the dashboard (Developers, SDK and attestation), separately for your
Android package and your iOS bundle id.

## 3. Play Console: background location declaration

Paste and adapt (replace the bracketed parts):

> [App name] uses location in the background to confirm a customer's home or business address as part of identity
> verification required by [regulator or the account opening process]. When the customer chooses to confirm their
> address this way, the app records the phone's location a few times an hour, mostly at night, for a few nights,
> and stops automatically when the check ends (at most [N] days). The customer can stop it at any time in the app.
> Background location is needed because the check confirms where the phone spends the night, when the app is not
> open. Customers who do not allow background location can confirm their address by checking in at the address
> instead. Location is not used for advertising, analytics or any other purpose.

Feature type: "Other" (identity and address verification). Not a core feature for every user: it is offered only
during an address check, and every customer has the check-in alternative.

## 4. Prominent disclosure

The SDK's first setup screen is the prominent in-app disclosure. It is shown before any location prompt, inside
your app, and the person must tap Continue (or choose "Check in instead"). It says:

- "[App name] collects your phone's location to confirm your home address, even when the app is closed or not in
  use."
- what is collected (location a few times an hour, mostly at night; nearby Wi-Fi and mobile networks, scrambled on
  the phone, never network names; still or moving, if allowed),
- that it stops by itself when the check ends, and how to stop it sooner,
- that checking in at the address is an alternative.

Tapping Continue records the consent `address.background_location` with the server before the system prompt
appears. The physical activity screen records `address.physical_activity` the same way, before its prompt.

## 5. Review video script (about 60 seconds)

Record on a test device with a fresh install, screen recording on.

1. Open the app and start the flow that verifies an address (show the menu path).
2. Enter an address and reach the observation step. Pause on the first setup screen: read out the disclosure
   ("collects your phone's location to confirm your home address, even when the app is closed or not in use").
3. Tap Continue. Show the location prompt; choose Precise and "While using the app".
4. Show our "Allow location all the time" screen, tap Open settings, choose "Allow all the time", come back.
5. Show the optional physical activity and notification screens (allow or skip).
6. Show "You're all set" and the progress screen from the app (`AddressCheck.open`), including "What's collected
   and how to stop".
7. Tap "Stop the whole address check" to show the person can stop it.
8. Optionally: repeat step 4 choosing "Keep while using the app", and show the check-in explanation that follows.

## 6. Data safety answers

| Question | Answer |
| --- | --- |
| Precise location: collected | Yes. Purpose: fraud prevention, security and compliance (address verification). Not shared for advertising. Processed in the background |
| Approximate location | Yes (the same readings) |
| App activity, other actions | No |
| Device or other IDs | Yes: a per-install key id for attestation (fraud prevention). Wi-Fi access point and cell identifiers are hashed on the device before upload |
| Collection optional? | Yes: the person can choose check-ins instead |
| Encrypted in transit | Yes |
| Deletion request | Yes, through your normal data request process; the window's readings follow Sense's retention (spec 20.4) |

Not collected: Wi-Fi network names (SSIDs), SIM serial (ICCID), subscriber id (IMSI), phone number. The heartbeat
sends the SIM operator code, carrier id, SIM country and state, read without any phone permission.

## 7. Battery

The budget is 3% of a 5,000 mAh battery per night on entry-class phones (SDK-20). The module stays inside it by
design: no wake lock beyond a burst (WorkManager holds one only while a job runs), each burst stops after 5 fixes,
3 accurate fixes, or 20 seconds; fused updates are balanced power and batched by the system; outside the nightly
window only the geofence is held; Wi-Fi scans are asked for at most every 30 minutes; batches are uploaded together
about hourly with a network constraint (arrivals and the setup test go at once). The server can retune the cadence
per device model.

The battery walkthrough (setup, and again on the progress screen while the check needs a fix) shows each step's
`text` exactly as the server wrote it, in the walkthrough's `locale`; a local general line is used only for a step
without `text`. A `retune` may replace the walkthrough.

## 8. Place time and the unannounced check-in

All local times the module uses (the nightly period, a shop's opening hours by weekday from `daily_periods`, check-in slots, the unannounced slot and its
reminders) are in the Place's time zone, the `time_zone` the server sends at setup or in a `retune`, not the
phone's. Only when the server sends none does the phone's zone stand in.

When the step includes an unannounced check-in (RE-24), setup asks the person, before the setup call, for a 3-hour
slot when they are usually at the address: the starts offered fit inside the check-in slots the server sent (on the
hour), else 06:00, 09:00, 12:00, 15:00 and 18:00, with 18:00 (the server's default) preselected. The chosen start is
sent as `unannounced_slot_start`. The module then sets a reminder at the start of that slot on every remaining day
(inexact alarms only, never an exact alarm), so the day of the check-in is not revealed. When the person opens the
unannounced check-in, in a run or from its notification, a 20-minute countdown starts; reopening it does not start
the 20 minutes again, the countdown never runs past the check-in's own expiry, and a check-in can be started only
while it runs.

## 9. Check-in reminders and a refused token

Check-in reminders (NT-CHECKIN-SLOT) are set on the phone, not sent by the server. Each time the progress screen
reads progress (and again after a check-in is sent), the module sets one reminder for every check-in slot still to
come that the server lists in `next_action.upcoming_slots` (up to 14; an older server sends only the next slot). A
reminder is at the slot's opening, moved to 07:00 when it falls between 21:00 and 07:00 Place time, and only when
that is still before the slot closes and before the token expires. Planning again replaces only that window's
check-in reminders; `AddressCheck.clear` removes every reminder. Reminders are inexact alarms, set again after a
reboot or at the next `configure`. Nothing is shown without the notification permission, which the module asks for
only from its own "Turn on reminders" offer on the progress screen.

When the server answers 401 to the phone's token, the phone keeps every queued reading and keeps collecting, and
tries the same token again after 15 minutes, 1 hour, 6 hours, then every 24 hours, and once at every app start,
until the token expires. Any success clears it; a new token from a reminder link starts uploads again at once.
Meanwhile `AddressCheck.status(context).notWorkingReason` is `token_refused`, so your app can say the check is not
working.
