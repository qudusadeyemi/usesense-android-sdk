# The door scan on Android (Human at Address, Phase 2b)

The door step of an address check can take one to three photos of the front of
the place (Phase 1) or, on phones that support ARCore, a guided scan from the
street or gate to the door. The scan ships as a separate, optional module so the
core SDK does not grow and never links ARCore. Without the module nothing
changes: the door step takes photos, and a phone that cannot scan is never
penalised.

## 1. Add the module

```kotlin
dependencies {
    implementation("ai.usesense:sdk:<version>")
    implementation("ai.usesense:sdk-address:<version>")   // Human at Address
    // Optional: the door scan. Same version as the SDK.
    implementation("ai.usesense:sdk-ar:<version>")
}
```

`ai.usesense:sdk-ar` depends on `ai.usesense:sdk-address` (the door step and the
`DoorScanProvider` hook live there), which depends on `ai.usesense:sdk`, so adding
only `sdk-ar` also works. Register the address module as usual
(`AddressCheck.configure(context)` or `AddressCheck.register()`); the scan needs
no code of its own: the address module finds it at runtime (a
`META-INF/services` entry, else the class name
`com.usesense.sdk.ar.ArDoorScanProvider`) and offers the scan when the server's
door step allows it and the phone can run it. Keep all three at the same version.

Requirements: minSdk 28 (as the SDK), the location permissions you already
declare for address steps, and the camera permission the SDK already declares.

R8: the module's consumer rules keep the provider class, so a minified app needs
nothing more.

`sdk-ar` and `sdk-address` are published to Maven Central and GitHub Packages
with the SDK. The JitPack build serves the core SDK only.


## 2. What the person sees

1. Our screen: three steps (start at the street or gate, walk slowly to the
   door, three photos are taken on the way), with "Start the scan" and "Take
   photos instead". Tapping Start records the `address.door_capture` consent
   before any system prompt, then asks for the camera and location.
2. If ARCore (Google Play Services for AR) is missing or out of date, the scan is
   offered once behind "Download and start". Declining or a failed install goes
   to photos, and the offer is not made again on this phone.
3. The scan screen: "Stand at the street or gate and tap Start", then walking
   guidance ("Tracking good", "Slow down" above 1.5 m/s, "Move the phone
   slowly" when tracking is limited; the progress bar waits while tracking is
   lost). After 10 seconds of lost tracking: start again or take photos.
4. "Stand facing your door" and "This is my door" once at least the minimum
   path and time are reached (5 m and 15 s unless the server says otherwise).
   Past the maximum (150 m or 120 s) the scan is discarded and photos are
   offered.
5. Review: the three photos, "Use this scan" or "Scan again".

The scan runs only in the foreground with the screen on. Leaving the app stops
it and discards what was recorded. No video leaves the phone: only poses,
sensor samples, three keyframes (JPEG, 960 px, quality 80, no EXIF) and a
depth summary are sent. Any failure, a server that has switched the scan off,
or a scan the server cannot use goes back to photos.

The payload also names the phone (manufacturer, model, Android version) so the
server can switch the scan off for a phone model without a release.

As with photos, no screen says or implies that images are blurred or
anonymised.

## 3. Google Play listing

- ARCore is declared **optional** in the module's manifest
  (`<meta-data android:name="com.google.ar.core" android:value="optional"/>`), and
  the camera, AR, barometer and compass features are marked not required. Your
  app stays available on every phone it was available on before; only phones
  that support ARCore are offered the scan.
- Do not add `android:value="required"` or
  `<uses-feature android:name="android.hardware.camera.ar" android:required="true"/>`
  to your own manifest: that would remove your app from phones without ARCore.
- Play may show "Google Play Services for AR" as an optional dependency; the
  scan asks the person before downloading it, once.
- Data safety: the scan sends precise location (already declared for address
  steps), photos (the three keyframes, as for door photos) and device motion
  and orientation measurements, all for the address check the person agreed to.
- Store listing and screenshots must not say that photos are blurred or
  anonymised.

## 4. Size

Measured on this release with `:sdk:assembleRelease` and
`:sdk-ar:assembleRelease`:

| Artifact | AAR |
| --- | --- |
| `ai.usesense:sdk` growth for Phase 2b: the hook (7 KB), the scan answer handling in the runner (about 75 KB) and the door capture out of a run, photos included (about 54 KB) | 135 KB (21.53 MB to 21.67 MB, +0.6%) |
| `ai.usesense:sdk-ar` | 120 KB |
| `com.google.ar:core:1.50.0` (pulled in by `sdk-ar`) | 366 KB |

In a minified universal release APK of the demo app, adding `sdk-ar` grows the
APK by 1.1 MB (124.4 MB to 125.6 MB); most of that is ARCore's small native
loaders for four ABIs (about 0.7 MB), so an ABI-split or App Bundle install
grows by roughly 0.4 MB. ARCore's AAR holds the Java API and that loader; the AR engine itself is the
"Google Play Services for AR" app on the phone, which is not part of your APK.
`play-services-location` is already a dependency of `sdk-address`, so `sdk-ar`
adds nothing there. (These figures predate the move of Human at Address into
`sdk-address`; the door step's code now counts against that module, not the core.)

## 5. Out of a run

When an address check is waiting for the door capture, the progress screen
(`AddressCheck.open`) shows "Capture the front now". It offers the scan (when
the module is present and the phone can scan) or photos, and sends them with the
check's token. No host code is needed.
