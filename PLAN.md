# abap2UI5 Mobile Shell — PoC Plan

Bring abap2UI5 apps to iOS and Android as a **native shell app** built on the
SAP mobile stack (SAP Mobile Services + SAP BTP SDK for iOS/Android), with the
UI rendered by the existing abap2UI5 frontend inside a WebView.

This is "Stage 2" of the abap2UI5 mobile strategy:

| Stage | Approach | Status |
|-------|----------|--------|
| 1 | SAP Mobile Start (Work Zone tiles on the phone) | available today, [documented](https://abap2ui5.github.io/docs/configuration/mobile_start.html) |
| **2** | **Generic native shell + WebView + native bridge** | **this PoC** |
| 3 | MDK / native rendering | not pursued (metadata mismatch, offline-first design) |

## Scope decision: online-only

abap2UI5 is a server-roundtrip architecture — every event loads the session
draft, runs `main`, and returns view/model JSON. The offline features of the
SAP mobile stack (Offline OData, sync) are structurally incompatible with
this. The shell is **online-only by design**; this is a documented product
decision, not a gap to close later.

## Architecture

```
┌─────────────────────────── device ───────────────────────────┐
│  Native shell app (iOS: Swift/WKWebView, Android: Kotlin)    │
│                                                              │
│  ┌ onboarding ─────────────┐   ┌ WebView ──────────────────┐ │
│  │ SAP BTP SDK flows:      │   │ abap2UI5 SPA (UI5 shell)  │ │
│  │ QR onboard, OAuth/SSO,  │──▶│ loaded from ABAP backend  │ │
│  │ passcode, biometrics    │   │                           │ │
│  └─────────────────────────┘   │  window.abap2ui5Native ◀──┼─┼── JS bridge
│  ┌ native services ────────┐   └────────────┬──────────────┘ │
│  │ barcode scan, toast,    │◀───────────────┘                │
│  │ device info, push token │      (promise-based calls)      │
│  └─────────────────────────┘                                 │
└───────────────────────────────┬──────────────────────────────┘
                                │ HTTPS (JSON roundtrips)
                 ┌──────────────▼──────────────┐
                 │ SAP Mobile Services (BTP)   │  auth, push, analytics,
                 │  └─ destination ────────┐   │  app lifecycle
                 └───────────────────────── │ ─┘
                                ┌──────────▼─────────┐
                                │ ABAP backend       │
                                │ abap2UI5 framework │
                                │ + your apps        │
                                └────────────────────┘
```

Key properties:

* **One generic client for all abap2UI5 apps.** The shell knows one URL; all
  UI logic stays in ABAP. App updates never require an app-store release.
* **Trivial embedding.** abap2UI5 is a single-URL SPA with all state held
  server-side in the session draft — there is no client state to persist,
  restore, or migrate in the shell.
* **Native bridge as progressive enhancement.** ABAP apps feature-detect
  `window.abap2ui5Native` and fall back to browser APIs (or hide the button)
  when running in a plain browser.

## Repository layout

```
PLAN.md                 this plan
bridge/                 bridge contract (source of truth for the JS shim)
  native-bridge.js      shared shim injected by both shells
  README.md             contract documentation
android/                Android shell (Kotlin, Gradle) — full PoC path
ios/                    iOS shell (SwiftUI + WKWebView, XcodeGen)
abap/                   sample abap2UI5 app exercising the bridge
```

## Bridge contract (v0)

Both shells inject `bridge/native-bridge.js` after page load. It exposes:

```js
window.abap2ui5Native = {
  available: true,
  platform: "android" | "ios",
  getDeviceInfo(): Promise<{platform, model, osVersion, appVersion}>,
  showToast(text): Promise<void>,
  scanBarcode(): Promise<string>,   // resolves with the scanned value
}
```

Phase 3 extended it additively to v1 (`version`, `getPushToken()`,
`biometricConfirm(reason)`); [bridge/README.md](bridge/README.md) holds the
current contract.

All methods are promise-based so ABAP-side JS is identical on both platforms.
The transport differs per platform (Android message channel of
androidx.webkit with an `@JavascriptInterface` fallback, iOS
`webkit.messageHandlers`) and is fully hidden by the shim. See
[bridge/README.md](bridge/README.md) for details and versioning rules.

## Phases

Status legend: ✅ implemented in this PoC · 🔶 implemented as far as possible
without SAP/Google/Apple accounts (remaining steps documented) · ⬜ open.

| Phase | Content | Status |
|-------|---------|--------|
| 0 | Plain shells + bridge v0 | ✅ |
| 1 | Onboarding, app lock, session handling | 🔶 QR onboarding, biometric app lock, background-expiry reload shipped; BTP SDK onboarding flow itself needs SAP repos |
| 2 | Push | 🔶 FCM/APNs wiring, deep links, MS device registration and ABAP push class shipped; needs Firebase/APNs/MS credentials to activate |
| 3 | First-class bridge integration | 🔶 iOS VisionKit scanner + bridge v1 (`getPushToken`, `biometricConfirm`) shipped; `z2ui5_cci.cc.NativeBridgeScan` in abap2UI5-addons/custom-controls (until 2026-12 in the abap2UI5 framework); controls for the other methods open |
| 4 | Hardening & distribution | 🔶 managed config both platforms, CI builds, `docs/DISTRIBUTION.md` checklist; pinning/CSP verification are real-device tasks |

The remaining work behind every 🔶 is broken down into an ordered,
dependency-annotated backlog in [docs/NEXT_STEPS.md](docs/NEXT_STEPS.md).

### Phase 0 — plain shells + bridge (this PoC)

No SDK dependency yet, so everything builds with stock tooling:

* Android shell: WebView, endpoint configurable in-app, bridge with
  `getDeviceInfo`, `showToast`, `scanBarcode` (ZXing).
* iOS shell: WKWebView, endpoint configurable, bridge with `getDeviceInfo`
  and `showToast`; `scanBarcode` rejects with `unsupported` (VisionKit
  DataScanner lands in Phase 3).
* Sample ABAP app (`abap/src/z2ui5_cl_mobile_poc.clas.abap`); since Phase 3 it
  scans through the control `z2ui5_cci.cc.NativeBridgeScan` of
  abap2UI5-addons/custom-controls (until 2026-12 the framework control
  `z2ui5.cc.NativeBridgeScan`).

**Exit criterion:** scan a barcode from an abap2UI5 app running inside the
Android shell against a real ABAP backend.

### Phase 1 — SAP Mobile Services onboarding (the actual "Mobile SDK" step)

Shipped SDK-free in this PoC: QR onboarding (plain URL or JSON payload with
Mobile Services host/app id — `Onboarding.kt`), biometric/device-credential
app lock (`AppLock.kt`, iOS `LocalAuthentication`), and reload-after-
background session handling on both platforms. Auth itself runs in the
WebView: the first request executes the backend's (or the MS destination's)
OAuth/SAML redirects and the session cookies persist in the WebView store.

Remaining — replace the plain URL entry with the BTP SDK onboarding flow:

* Create a *Mobile Application* in the Mobile Services cockpit with a
  destination pointing at the ABAP system (`/sap/bc/...` or cloud HTTP
  service of abap2UI5).
* Android: `com.sap.cloud.android:onboarding` / foundation flows — QR
  onboarding, OAuth against Mobile Services, passcode/biometric app lock.
* iOS: SAPFoundation `OnboardingFlow` equivalent.
* **Session handover to the WebView is the critical piece:** after
  onboarding, copy the OAuth session into the WebView so the SPA's JSON
  roundtrips are authenticated — Android via `CookieManager` +
  intercepting `WebViewClient.shouldInterceptRequest` (attach
  `Authorization` header), iOS via `WKWebsiteDataStore` cookie injection or
  `WKURLSchemeHandler`. Both SDKs ship helpers for authenticated WebViews;
  evaluate those first before hand-rolling.
* Handle token refresh + session timeout (re-run flow, then reload SPA).

Note: the BTP SDK artifacts are pulled via SAP's repositories/SDK assistant
(SAP account required) — that is why Phase 0 deliberately builds without them.

### Phase 2 — push notifications

The feature that justifies the whole effort. Shipped in this PoC:

* Android: `PushService` (FCM, activates only when a `google-services.json`
  is present — builds stay account-free without it), notification channel,
  deep link via data key `url`, device registration against the MS push
  runtime API (`MobileServicesPush.kt`).
* iOS: APNs registration, token exposed via `getPushToken()`, notification
  tap → deep link (`AppDelegate`).
* ABAP: `z2ui5_cl_mobile_push` — thin client for the MS backend push API,
  sends alert + deep-link URL to all devices of a user.

Remaining to activate: Firebase project/`google-services.json`, APNs key +
signed build with `aps-environment`, MS push credentials — plus the Phase-1
session for the runtime registration call (it returns 401 unauthenticated;
the BTP SDK's push helper closes exactly this gap).

### Phase 3 — first-class bridge integration in abap2UI5

Shipped in this PoC:

* iOS barcode scanning via VisionKit `DataScannerViewController`
  (`BarcodeScanner.swift`) — both platforms now implement the full contract.
* Bridge contract v1: `getPushToken()` and `biometricConfirm(reason)` added
  (additive, feature-detectable).
* `z2ui5_cci.cc.NativeBridgeScan` — a community control of
  abap2UI5-addons/custom-controls (`app/webapp/cc/NativeBridgeScan.js`,
  builder `z2ui5_cl_cci_native_scan`), so a scan result arrives as an
  ordinary event argument instead of hand-written JS. It was added to the
  abap2UI5 framework as `z2ui5.cc.NativeBridgeScan` and moved to
  custom-controls on 2026-12-12 with the same attributes and events; a
  system needs custom-controls installed. Apps write the control with
  `z2ui5_cl_ui5_view_builder` (`ns = z2ui5_cci`,
  `xmlns:z2ui5_cci="z2ui5_cci.cc"`), as the sample does, or with the
  addon's builder. The shim fires
  `abap2ui5native:ready` once it is defined, so a control that rendered
  before Android injected the bridge renders again.

Remaining: controls for `getDeviceInfo`, `showToast`, `getPushToken` and
`biometricConfirm` as concrete apps need them — the `html:script` +
`follow_up_action` workaround of Phase 0 no longer runs (the framework's CSP
has no `'unsafe-inline'` and follow-up actions are data, not code);
contract extensions (NFC, share sheet) as needed.

### Phase 4 — hardening & distribution

Shipped in this PoC: managed configuration on both platforms (Android
restrictions schema, iOS `com.apple.configuration.managed`) covering the
endpoint, an enforceable app lock and screenshot protection; TLS enforced
with no cleartext and a pinning template ready to fill in; a WebView version
floor the Android shell warns about; CI that builds both shells, runs unit
tests and gates the bridge contract (`.github/workflows/`); and the guides
[`docs/DISTRIBUTION.md`](docs/DISTRIBUTION.md) (EMM rollout, store strategy,
security checklist) and [`docs/TESTING.md`](docs/TESTING.md) (device
verification runbook).

Remaining (real-device/production tasks): the certificate-pinning decision,
CSP verification on hardened UI5 settings, log upload and analytics via
Mobile Services (needs Phase-1 SDK onboarding).

## Risks / open questions

| # | Risk | Mitigation |
|---|------|-----------|
| 1 | Auth handover SDK session → WebView (cookies vs. header injection) | Phase 1 spike; both SDKs document authenticated-WebView patterns |
| 2 | WebView feature drift (old Android System WebView on managed devices) | set `minSdk` 26+, document minimum WebView version |
| 3 | Session draft timeout while app is backgrounded | reload SPA on resume after timeout; abap2UI5 handles expired drafts server-side |
| 4 | Users expect offline | explicit scope statement (see above), communicate early |
| 5 | Bridge API sprawl | contract versioned in one file, additions only via PR review |

## Running the PoC

* **Android:** open `android/` in Android Studio (or `gradle assembleDebug`
  with Gradle 8.9 and Android SDK 35 — the repo carries no wrapper), or take
  the debug APK from CI (docs/TESTING.md section 0); run, enter your abap2UI5 URL
  (e.g. `https://<host>/sap/bc/z2ui5?sap-client=100`).
* **iOS:** `brew install xcodegen && cd ios && xcodegen generate`, open the
  generated `Abap2UI5Shell.xcodeproj`, run on a device/simulator, enter the URL.
* **ABAP:** pull this repository with abapGit (it installs `abap/src/`;
  requires abap2UI5 and, installed before it,
  [custom-controls](https://github.com/abap2UI5-addons/custom-controls)
  with `z2ui5_cci.cc.NativeBridgeScan`), start
  `z2ui5_cl_mobile_poc` inside the shell, press Scan.

CI builds both shells on every change, so they compile; what has not been
done is running them against a real backend. The checks to work through on
a device are in [`docs/TESTING.md`](docs/TESTING.md).
