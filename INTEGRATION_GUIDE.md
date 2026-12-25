# Sense Android Integration Guide

## How Verification Works

1. Your app initializes the Sense SDK with your API key (once, in `Application.onCreate()`)
2. When you need to verify a user (e.g., during onboarding), call `startVerification()` with a callback
3. The SDK launches a full-screen camera Activity
4. The user completes a short challenge (5-15 seconds): following a dot, turning their head, or speaking a phrase
5. The SDK captures frames, sensor data, and optional audio, then uploads everything encrypted to Sense servers
6. Server-side analysis runs three independent pillars (DeepSense, LiveSense, MatchSense) in parallel
7. The SDK receives a preliminary result -- use this for UI feedback (show success/failure screen)
8. The definitive verdict is delivered to **your backend** via HMAC-signed webhook -- this is what you use for access-control decisions
9. One credit is consumed per completed session, regardless of the decision

```
┌──────────┐     ┌──────────────┐     ┌─────────────┐     ┌──────────────┐
│ Your App │     │ Sense SDK    │     │ Sense API   │     │ Your Backend │
└────┬─────┘     └──────┬───────┘     └──────┬──────┘     └──────┬───────┘
     │ initialize()     │                     │                   │
     │─────────────────>│                     │                   │
     │                  │  validate API key   │                   │
     │                  │────────────────────>│                   │
     │                  │         OK          │                   │
     │                  │<────────────────────│                   │
     │   ready          │                     │                   │
     │<─────────────────│                     │                   │
     │                  │                     │                   │
     │ startVerification│                     │                   │
     │─────────────────>│                     │                   │
     │                  │ POST /v1/sessions   │                   │
     │                  │────────────────────>│                   │
     │                  │  challenge config   │                   │
     │                  │<────────────────────│                   │
     │                  │                     │                   │
     │    [SDK launches camera Activity, user completes challenge]│
     │                  │                     │                   │
     │                  │ POST /signals       │                   │
     │                  │────────────────────>│                   │
     │                  │ POST /complete      │                   │
     │                  │────────────────────>│                   │
     │                  │   SDK result        │                   │
     │  onSuccess()     │<────────────────────│                   │
     │<─────────────────│                     │                   │
     │                  │                     │  webhook (verdict)│
     │                  │                     │──────────────────>│
     │                  │                     │                   │
```

## Why Three Independent Pillars?

Most verification providers return one confidence number. If channel integrity fails but liveness passes, a single composite score hides the risk.

Sense scores each dimension independently:

- **DeepSense** (Channel & Device Integrity): App attestation via Play Integrity, runtime integrity checks (emulator, root, hooking frameworks), capture pipeline analysis. Produces a `channelTrustScore` (0-100).
- **LiveSense** (Multimodal Proof-of-Life): Facial dynamics, visual integrity, temporal coherence, presentation attack detection, environmental corroboration, challenge compliance, audio authenticity. Produces a `livenessScore` (0-100).
- **MatchSense** (Identity Collision Detection): 1:N face search (enrollment), 1:1 verification (authentication), cross-identity risk scoring, face quality assessment. Produces a `matchSenseRiskScore` (0-100).

A critical failure in any pillar cannot be masked by strong scores in others. Default verdict logic: "weakest link" -- any pillar failing results in rejection. Organizations can configure majority vote or weighted composite via the dashboard.

**Note**: These pillar scores are delivered to your backend via webhook. The SDK result is intentionally redacted to prevent reverse-engineering of the analysis logic.

## Choosing a Session Type

| Use Case | Session Type | Notes |
|----------|-------------|-------|
| User onboarding | `ENROLLMENT` | Creates a new identity record |
| Account creation | `ENROLLMENT` | Runs 1:N duplicate detection |
| Login verification | `AUTHENTICATION` | Requires existing `identityId` |
| Transaction confirmation | `AUTHENTICATION` | 1:1 verification + 1:N scan |
| Periodic re-verification | `AUTHENTICATION` | Confirms identity hasn't changed |

Both session types run all three pillars. Enrollment creates an identity record; authentication requires one to exist.

## Challenge Types

The server selects challenges dynamically. The SDK handles all challenge presentation automatically:

- **Follow Dot**: An animated dot traces a path on screen. The user tracks it with their face. Tests facial dynamics and liveness.
- **Head Turn**: The user is asked to turn their head in specified directions (left, right, up, down). Tests 3D presence and presentation attack resistance.
- **Speak Digits** (`speak_phrase`): The user reads 4 to 6 digits aloud. Tests audio authenticity and deepfake detection via DSP analysis. If the microphone is refused or can't record, the person can choose "Do a head movement instead": the SDK asks the server (`POST /v1/sessions/:id/challenge-fallback`) to swap it for a Follow Dot of the same strength.

Challenge selection is controlled server-side. The SDK presents whatever challenge the server assigns.

Since 4.13.0 every session starts with the selfie scan, and a movement runs on the same scan screen (the ring around the oval turns the challenge colour, Sense purple unless your brand sets `capture.challenge`):

- **Before the scan** (the session's policy already has a challenge): the primer says "Two quick steps", and the movement follows straight on from the scan.
- **After the scan** (the server asks for an extra check in the /signals response): a "One more quick check" sheet, then the movement, then a second upload.

If the face leaves the oval, the movement pauses and says what to fix; it never fails on the device. Since 4.14.0, Head Turn and Follow Dot follow the person: each step ends once the head has reached it and held for a moment. A step not reached after 4 s gets the one hint of the check and the same time again, then the server decides. The back button asks "Leave verification?" first; leaving cancels the verification (`onCancelled`).

## Branding the Capture Screens

Since 4.13.1 every capture screen follows your brand (BRAND-v1): primers, sheets,
the upload sheet, result and error pages, the leave and help dialogs and the
loading screens. Set it on the dashboard (Brand page), or in code, which wins
field by field:

```kotlin
UseSense.initialize(context, UseSenseConfig(
    apiKey = "pk_...",
    branding = BrandingConfig(
        displayName = "Acme Bank",
        appearance = FlowAppearance(
            mode = FlowAppearance.Mode.LIGHT,           // light | dark | auto; unset keeps the dark capture pages
            colors = AppearanceColors(primary = "#1F7A4D", background = "#FFFFFF", foreground = "#13261C"),
            typography = AppearanceTypography(displayFamily = "Georgia", fontFamily = "Inter"),
            shape = AppearanceShape(radius = 12, buttonRadius = 999),
            capture = AppearanceCapture(challenge = "#FF4FA3"),
        ),
        copy = FlowCopy(capture = CaptureCopy(strings = mapOf("leave.keepGoing" to "Stay"))),
    ),
))
```

- The camera is always dark. Brand colours appear there only as accents (the
  ring, the extra-check ring, warnings), and only when they reach 3:1 contrast;
  a darker primary is lightened for the ring until it does.
- Fonts: a family name maps to a font resource of the same name in your app
  (`Inter` -> `R.font.inter`), else to the matching system family. The SDK
  can't download web fonts.
- `copy.capture` keys (`primer.selfieTitle`, `leave.keepGoing`, ...) override
  the shipped English; `{app}` is your display name and `{side}` the direction.
- The shutter, the camera background, guidance text, the fill light, the
  colour sequence and "Powered by Sense" are fixed.

## Handling the Verdict

### On the client (SDK result)

The `UseSenseResult` provides a redacted decision for UI feedback:

```kotlin
override fun onSuccess(result: UseSenseResult) {
    when {
        result.isApproved -> {
            // Show success screen immediately
            navigateToSuccessScreen()
        }
        result.isPendingReview -> {
            // Show "verification in progress" state
            showPendingReviewScreen(result.sessionId)
        }
        result.isRejected -> {
            // Show rejection, optionally allow retry
            showRejectionScreen(allowRetry = true)
        }
    }
}
```

**NEVER** gate access based solely on the SDK result.

The SDK shows its own result page (verified, being checked, couldn't verify) and calls `onSuccess` when the person taps Done. Two options change this:

```kotlin
UseSenseConfig(
    apiKey = "...",
    // Your app shows its own screens: the decision goes straight to onSuccess.
    showResultScreens = false,
    // "Try again" on a rejection, with tips, up to this many times (default 0).
    maxRetries = 1,
)
```

With `maxRetries = 0` (the default) a rejection says "Please contact [your app] for help" and offers no retry. Each retry is a new session. Inside a Flow, the Flow's own retry policy applies instead.

### On your backend (webhook)

The webhook is the authoritative source. It contains the full scoring breakdown:

1. Verify the HMAC-SHA256 signature (see [README webhook section](README.md#server-side-webhook-verification))
2. Map the decision to your business logic:
   - `approved`: Proceed with account creation / login / transaction
   - `rejected`: Block the action, log the attempt
   - `manual_review`: Queue for human review, or auto-approve after delay based on your risk tolerance

### Retry Logic

| Scenario | Action |
|----------|--------|
| Network/timeout failure | Start a new session |
| User cancelled | Allow immediate retry |
| Rejected | Allow retry (recommend max 3 attempts; `maxRetries` lets the SDK offer it) |

Each retry creates a new session and consumes one credit (if the session completes).

## Silent device check (Your KYC)

Use this when you keep another KYC provider (MetaMap, Smile ID, Sumsub, ...) and want Sense's device evidence next to it. The SDK runs headless: no screens, no camera, no permission prompts.

1. **Your server** calls `POST /v1/device-checks` with `{ "user_ref": "...", "platform": "android" }` and hands the app `deviceCheckId`, `token` (`dct_`, one use, 15 minutes) and `nonce` (`dn_`).
2. **The app** calls `check.start()` before the provider's SDK opens. The SDK collects the camera-free DeepSense signals (a Play Integrity token whose `requestHash` is SHA-256 of the nonce, emulator, root, debug, Play services, security patch, hardware keystore, device and session context, a per-install id) and posts them to `/v1/sdk/device-checks/:id/signals` with `phase: "start"`.
3. **The provider** runs as usual, with `deviceCheckId` in its metadata, mapped to the Sense field "Device check id" in your Your KYC connection (or link by sending the same user reference to both).
4. **Optionally** the app calls `check.finish()` after the provider closes, which sends the camera inventory (`CameraManager` ids and characteristics; no camera is opened).

```kotlin
// deviceCheckId, token and nonce come from your server's POST /v1/device-checks.
val check = UseSense.deviceCheck(context, DeviceCheckConfig(deviceCheckId, token, nonce))

lifecycleScope.launch {
    val started = check.start() // DeviceCheckResult.Sent or DeviceCheckResult.Failed; never throws
    if (started is DeviceCheckResult.Failed) Log.w("KYC", "device check ${started.error.code}")

    // Your provider, with the device check id in its metadata.
    kycProvider.start(activity, metadata = mapOf("device_check_id" to deviceCheckId))
}

// Later, when the provider's flow has closed (optional), with the same `check`:
lifecycleScope.launch { check.finish() }
```

The device only learns that the signals arrived (202): the score, verdict and flags go to your server (`GET /v1/device-checks/:id`) and into the Your KYC decision. The SDK retries once on a 5xx, 429 or dropped connection, bounds each call by `DeviceCheckConfig.timeoutMs` (45 s by default) and reports refusals as `DeviceCheckError` codes (`TOKEN_EXPIRED`, `NONCE_MISMATCH`, `OUT_OF_ORDER`, ...); see the README for the full table. Do not block the provider's flow on a failed check.

On Android the camera inventory carries no driver names, so `finish` cannot show Sense a virtual camera driver the way a browser's camera labels can; it is sent for completeness and parity with the web and iOS SDKs.

## Human at Address (optional module)

Address verification (the location, address, check-in, door and agent visit steps of a Flow, background observation,
and the address progress screen, reminders and deep links) ships as a separate artifact, `ai.usesense:sdk-address`,
at the same version as the SDK. Add it only if your Flows verify addresses; an app without it carries none of its code,
permissions, manifest entries or dependencies (Google Play services location, WorkManager).

```kotlin
dependencies {
    implementation("ai.usesense:sdk:<version>")
    implementation("ai.usesense:sdk-address:<version>")
    // Optional, for the door scan on ARCore phones (depends on sdk-address):
    // implementation("ai.usesense:sdk-ar:<version>")
}
```

Register it once at app start. `AddressCheck.configure(context)` registers it and restores background observation
after a cold start or a reboot, so it is the usual call; `AddressCheck.register()` registers only.

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AddressCheck.configure(this)
    }
}
```

Registered, the Flow runner announces the address capabilities (`address_capture_v1`, `agent_visit_v1`, and
`location_v1`, `check_in_v1`, `door_photo_v1`, `door_scan_v1` and the observation ones when your manifest and the phone
allow them) and shows those steps. Not registered, it announces none of them and the server sends its fallback: a
plain form for an address step, so a typed address still works.

The public entry is `AddressCheck` (`configure`, `register`, `open`, `handle`, `handleNotification`, `status`, `stop`,
`clear`), the same name as on iOS. The permissions and Play Console material are in the README ("Location",
"Address steps") and [docs/address-observation.md](docs/address-observation.md).

## Android-Specific Considerations

### Activity Lifecycle

`startVerification()` launches a new Activity. Your calling Activity may be paused or even destroyed (low memory).

The result is delivered via the `UseSenseCallback` you provide. If using the callback in an Activity, be aware of recreation on rotation. Recommended pattern:

```kotlin
class VerifyActivity : AppCompatActivity() {

    private val callback = object : UseSenseCallback {
        override fun onSuccess(result: UseSenseResult) {
            // Handle result
        }
        override fun onError(error: UseSenseError) {
            // Handle error
        }
        override fun onCancelled() {
            // Handle cancellation
        }
    }

    private fun startVerification() {
        UseSense.startVerification(
            activity = this,
            request = VerificationRequest(sessionType = SessionType.ENROLLMENT),
            callback = callback,
        )
    }
}
```

### Process Death

If the system kills your process while the Sense camera Activity is in the foreground, the session is lost. The SDK handles this gracefully -- the callback receives an error or cancellation when the user returns. No credit is consumed for incomplete sessions.

### Background Restrictions

The SDK uploads frames in the foreground. It does not use background services or WorkManager (only the optional
address module uses WorkManager, for background observation). If the user switches apps mid-session, the session will timeout.

### Emulator Support

The SDK can run on emulators for basic UI testing, but DeepSense channel trust scores will be very low (emulator detection triggers). For realistic testing, always use a physical device. Play Integrity attestation will fail on emulators.

## Data Privacy

- Face images and optional audio are uploaded encrypted and processed server-side
- No biometric data is stored on the user's device
- Face templates are stored server-side in your organization's isolated collection
- Configurable data retention policies via the dashboard
- GDPR/CCPA privacy request support available

## Going to Production Checklist

1. Switch from sandbox to production API key
2. Set `environment` to `PRODUCTION` in `UseSenseConfig` (or use `AUTO`)
3. Purchase credits in the [Sense dashboard](https://watchtower.usesense.ai)
4. Configure your webhook endpoint for production
5. Test full flow end-to-end on physical devices (multiple OEMs recommended)
6. Ensure your backend handles all three decision types (`APPROVE`, `REJECT`, `MANUAL_REVIEW`)
7. Set up low-credit alerts (webhook: `billing.credits_low`)
8. Register your production signing key in Google Play Console for Play Integrity
9. Test with R8/ProGuard minification enabled
10. Test on minimum supported API level (28) device if possible
