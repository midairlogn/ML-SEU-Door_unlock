# AGENTS.md — Development Guidelines

## Project Overview

Android app (Java + XML) for SEU door lock control. Replaces the original 住理生活 (Zhuli Life) hybrid WebView app with a native implementation supporting phone+password login, NFC door unlock, and BLE door unlock.

- **applicationId**: `com.whxinna.userplatform` (MUST match original so door-tag AAR dispatch routes to this app when it is not in the foreground)
- **Java package**: `com.midairlogn.seodorunlock` (source lives here; applicationId differs for NFC AAR compatibility)
- **Min SDK**: 24 (Android 7.0) / **Target SDK**: 36 (edge-to-edge enforced; activity roots use `android:fitsSystemWindows="true"`)
- **Build**: Gradle, AndroidX, Java 11+, AGP 9.5.3

## Build & Run

```bash
./gradlew assembleDebug          # build debug APK
./gradlew assembleRelease        # release (ProGuard enabled, see app/proguard-rules.pro)
./gradlew testDebugUnitTest      # JVM unit tests (crypto vectors, frame parsing, policy gating)
./gradlew :app:lint              # Android lint (config in app/lint.xml)
```

CI (`.github/workflows/build.yml`) runs lint, unit tests, and both APK builds on push/PR.
The `benchmark/` directory is empty.

## Architecture

Single-module Gradle project. All source under `app/src/main/java/com/midairlogn/seodorunlock/`:

| Package | Key Files | Role |
|---|---|---|
| (root) | `App.java`, `SettingsActivity.java`, `AppExecutors.java`, `UnlockManagerHolder.java` | Application class, settings, thread pools (shared I/O pool + dedicated NFC pipeline), app-scoped unlock managers |
| `crypto/` | `CRC8.java`, `RC4.java`, `KeyDerivation.java`, `CryptoUtils.java` | Shared NFC/BLE crypto primitives, hex/nonce helpers |
| `nfc/` | `NfcUnlockManager.java`, `NfcCommandBuilder.java`, `NfcOpenPolicy.java`, `NfcTagSource.java`, `NfcPendingActivity.java` | Tag pipeline (per-channel timing, recovery toggle, preemption), 40-byte frame build/parse, digital-key activation, tag intent forwarder |
| `ble/` | `BleUnlockManager.java`, `BleCommandBuilder.java` | 20-byte BLE frame + GATT connect flow + activation + stale-credential refresh |
| `api/` | `AuthApi.java`, `CredentialApi.java`, `ApiClient.java`, `CredentialRefreshPolicy.java`, `JsonSalvage.java` | Login (async + `loginSync` for silent re-login), captcha, credential sync/refresh, request signing, dirty-payload salvage, refresh gating policy |
| `alipay/` | `AlipayAuth.java` | Alipay AIDL authorization |
| `storage/` | `SecurePrefs.java`, `CredentialCache.java` | Android Keystore + AES-GCM encrypted prefs, login-revision guard |
| `ui/` | `SplashActivity.java`, `LoginActivity.java`, `PhoneLoginBottomSheet.java`, `MainActivity.java`, `CaptchaDialogFragment.java`, `StatusPulseView.java` | Entry routing, phone+password login, main unlock screen |
| `model/` | `LoginResponse.java`, `DoorLockInfo.java`, `DoorResponse.java`, `BleResponse.java`, `NfcActivationStep.java` | Data classes |

## Coding Conventions

- **Java only** — no Kotlin, no Compose
- **XML layouts** with Material Design 3
- **OkHttp3** for HTTP, no Retrofit
- **Async**: `ExecutorService` + `Handler`, no RxJava/Coroutines
- **NFC**: `NfcAdapter.enableReaderMode()` with `FLAG_READER_NFC_A`, NOT `enableForegroundDispatch`
- **Logging**: `android.util.Log`, tag prefix `ZL_`
- **i18n**: English default (`values/`), Chinese (`values-zh/`)

## Critical Constraints

1. **`applicationId` MUST be `com.whxinna.userplatform`** — field NFC tags contain an AAR for this package; changing it breaks tag-driven wake-up of the app when it is not in the foreground. Android only reads tags while the screen is on (and the device is unlocked on Android 10+) — no app can read tags with the screen off (see `docs/PROTOCOL_REFERENCE.md` §9.4).
2. **`NfcA.transceive()` sends the entire 40-byte frame in one shot** — do NOT use page writes (`0xA2`).
3. **RC4 and CRC8 use exact constants from `docs/PROTOCOL_REFERENCE.md` §5** — any deviation breaks lock communication.
4. **BLE GATT UUIDs are fixed**: Service `0xFF12`, Write `0xFF01`, Read/Notify `0xFF02`.
5. **Project ID and App ID are dynamic** — obtained from login response (`server_info.project_id` / `server_info.app_id`). Defaults: `21048` / `20104`.
6. **Business request nonce is 32 characters** (same as auth). Both use `generateNonce(32)`.
7. **Digital credential activation** — when `credentialHex` is blank but `deviceId` > 0, the app must run the NFC/BLE activation handshake (`command/create` → transceive → `command/parse` loop) before unlocking.
8. **Cached `session_secret` expires server-side** — any newer login (this app or another device) invalidates it; business requests then fail with `api_sign_error`. Recovery: silent re-login with stored phone/password (`AuthApi.loginSync`) and retry once (see `docs/PROTOCOL_REFERENCE.md` §11).
9. **Signed set must equal sent set** — never send a query/form param with an empty value; empty params are stripped before signing (`ApiClient.withoutEmptyParams`). A param present-but-empty in the request while absent from the sign source breaks the signature.
10. **NFC response authenticity** — a response frame counts as success only when the CRC verifies AND the command byte echoes `0x0D` AND the result code is `0`/`23`. Rotated chain keys (frame bytes 7..39) may be persisted only for result codes `0`/`23`/`27`; never from failure frames (`24`/`25`), never from a CRC-broken frame (`DoorResponse.isSuccess` / `NfcCommandBuilder.parseResponse` enforce this).
11. **Stale credentials are `{24, 25, 27}`** — all three are refreshed and the command re-sent within the same door-lock session. `27` prefers the key carried in the response frame (NFC) or the `0x76/0x77` refetch (BLE), falling back online; `24/25` refresh online and must reject a server response identical to the rejected credential. Exactly one refresh-and-retry per unlock.
12. **Intent-dispatch channel rules** — resolve `device_id` from the intent's delivered NDEF (never re-read tag memory there), single fast attempt (1200 ms), then recover by toggling reader mode off/on (3 rounds) and retrying on the re-reported tag. New tag events preempt the in-flight attempt; they are never dropped by a busy gate. The tag intent is handled before permission prompts and credential sync at cold start. Reader mode stays armed on every in-app screen (any tab, Settings): an accepted tag switches the main screen to the NFC view (`NfcCallback.onUnlockStarted`), persists that selection like a manual toggle, and cancels an in-flight BLE attempt (`BleUnlockManager.cancel`) so a late BLE failure cannot overwrite the NFC outcome; never disable reader mode on tab changes — the dispatcher is only the fallback for when the app is not in the foreground.
13. **Login-revision guard** — background operations capture `CredentialCache.getSessionRevision()` before any network call and verify it before every `saveDoorLock`, so a late callback cannot write one account's door-lock data into another account's session.
14. **Credential freshness timestamp** — `updatedAt` advances only when the server actually delivered a credential (or the lock delivered a rotated one). Falling back to the stored credential must not advance it, or the 24 h staleness gate never triggers.
15. **The lock is authoritative after rotation** — after a BLE `0x76/0x77` refetch (or an NFC `27` frame key), the lock-provided credential is never overwritten with the server's copy; server re-sync after rotation is metadata-only (`CredentialApi.syncCredentialMetadata`).
16. **Silent refresh rate limit** — the background credential refresh runs only when the credential is unconfirmed for ≥24 h and at most once per 6 h (`CredentialRefreshPolicy`), and never while an unlock is in progress.

## Security Notes

- Passwords sent as plaintext in GET params (server limitation)
- Credentials stored with Android Keystore + AES-GCM — never log sensitive data
- Authorization payloads (Alipay `auth_code`, trace tokens) are never logged, not even at debug level — only the result status is
- Session secret rotates each login — always use latest for signing

## Protocol Reference

`docs/PROTOCOL_REFERENCE.md` is the source of truth for all crypto constants, frame formats, API endpoints, and signing logic. `docs/RESEARCH_FINDINGS.md` has reverse-engineering notes. `backup/` holds older copies.
