# ai.usesense:sdk-address (Human at Address)

The optional address module of the UseSense Android SDK. Add it next to
`ai.usesense:sdk`, at the same version, only if your Flows verify addresses.

```kotlin
dependencies {
    implementation("ai.usesense:sdk:<version>")
    implementation("ai.usesense:sdk-address:<version>")
}
```

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AddressCheck.configure(this)   // registers the module; or AddressCheck.register()
    }
}
```

## What it holds

- The Flow steps: location (with the optional building photo), address,
  check-in, door photos (and the hook for the `ai.usesense:sdk-ar` door
  scan), agent visit, the observation setup, and "This is wrong" on the result.
- Background observation: geofence, batched fused location, Activity
  Recognition, Wi-Fi and cell readings, WorkManager jobs, the boot receiver
  and the install's Keystore device key.
- The progress screen, reminders and deep links: `AddressCheck`.

The core SDK carries none of this: no code, no manifest entry and no
dependency (Google Play services location and WorkManager come with this
module).

## How it plugs in

At app start `AddressCheck.register()` (also called by every
`AddressCheck.configure`) registers the module with the core Flow runner
through `FlowRunnerExtensions`. The runner then:

- announces the module's capabilities with its own: `address_capture_v1` and
  `agent_visit_v1`, plus `location_v1`, `check_in_v1`, `door_photo_v1`,
  `door_scan_v1`, `residency_observation_v1` and the observation signals
  (`activity_v1`, `radio_wifi_v1`, `radio_cell_v1`, `pressure_v1`) when the
  host's manifest and the phone allow them;
- hands each pending action of the kinds `location`, `address`, `check_in`,
  `door`, `observation` and `visit` to the module, which renders it inside the
  runner Activity.

Without registration none is announced, and an action of those kinds is
unsupported, exactly as in an SDK without Human at Address. The server sends a
plain form for an address step to a client that did not announce
`address_capture_v1`.

The extension point is marked `@InternalUseSenseApi`: it is a contract
between the UseSense modules, not an API for host apps.

## Permissions

The module declares no permission. The host declares what it wants: location
for location, check-in and door steps, and background location (and the
optional observation permissions) for observation. See the SDK README
("Location", "Address steps") and `docs/address-observation.md`.

## Wrappers

React Native and Flutter wrappers add the `sdk-address` dependency to their
Android build (optionally, behind a flag) and call `AddressCheck.register()`
or `AddressCheck.configure(context)` from their plugin's initialisation.
