# Data safety: what the code collects

`distribution/data-safety.csv` is the Play Console's **Data safety** declaration, kept exactly as the Console exports it. `.github/workflows/data-safety.yml` submits it to Play on every push to `main` that changes it, or on a manual dispatch from `main`. This file is what a reviewer checks the CSV against. The CSV was seeded from the owner's Console export (App content → Data safety → Export to CSV), because the API cannot read the live form, and was then corrected against this file (#245). A merge only submits it: the owner then sends the change for review from the Console's Publishing overview, and Play reviews it from there. It lists, for each kind of data, the code that touches it, where the data goes, and what gates it.

The CSV decides what is declared. This file only records what the code does. When the two disagree, either the code changed without the declaration, or the declaration is wrong. In both cases fix the CSV, or this file, in the same PR.

## Leaves the device, to the developer's Firebase project

Only built with `google-services.json`. Without it, `NoOpCrashReporter` is bound and nothing is sent (`di/DiagnosticsModule`). Crash reporting is **optional, and off until the user opts in**. The manifest denies collection until the stored choice is read. Firebase Analytics and its marketing-measurement consent were removed in #204.

| Data | Code | Gate |
| ---- | ---- | ---- |
| Crash logs: stack traces, messages scrubbed of paths and URIs | `diagnostics/CrashlyticsCrashReporter`, `ScrubbingUncaughtExceptionHandler`, `CrashReportSanitizer` | Diagnostics consent: `DiagnosticsConsentGate`, `ConsentRepository.diagnostics` |
| Diagnostics: non-fatal failure reports, and coarse state keys (recording on or off, premium, billing resolved, upload mode, Drive connected, segment-count bucket) | `diagnostics/CrashContextKeys`, the `CrashReporter.recordNonFatal` call sites listed in CLAUDE.md (#129) | Diagnostics consent |
| Diagnostics: breadcrumb log lines sent with each report (sync gate state, an upload attempt's HTTP status or exception class, a non-fatal's constant context), scrubbed by `CrashReportSanitizer` | `crashReporter.log` in `data/cloud/CloudSyncManager`, `data/cloud/SavedRecordingUploader`, `diagnostics/CrashlyticsCrashReporter` | Diagnostics consent |
| Collected automatically by the Crashlytics SDK with every report, such as device model, OS version, app version, orientation, free memory and disk | Crashlytics SDK, no app code | Diagnostics consent |
| Device or other IDs, for diagnostics: Crashlytics' installation UUID and the Firebase installation ID, sent with every crash and non-fatal report | Crashlytics SDK, behind `diagnostics/CrashlyticsCrashReporter` | Diagnostics consent |

What is never sent: recording names, URIs, paths, exact durations or timestamps, account email, Drive ids. `setUserId` is never called, and the advertising ID is never read.

## Leaves the device, to the user's own Google Drive

Premium only (`SubscriptionGate`), and only after the user connects Drive. The app requests only the `drive.file` scope, so it reaches only the files it created. Nothing goes to the developer.

| Data | Code | Gate |
| ---- | ---- | ---- |
| Audio: one-minute recording segments, uploaded to `BackRecorder/staging`. Segments recorded more than 72 hours ago are deleted (#239), except after a long interruption (an hour or more of stale audio, or a gap of 12 hours or more beyond the 72-hour limit), when they are moved to `BackRecorder/recovery_<timestamp>` and kept until the user deletes them | `data/cloud/CloudSyncManager` (`handleStaleFiles`), `DriveCloudStorage.uploadSegment`, `moveToRecoveryFolder` | `CloudSyncManager.canSyncNow()`: upload mode not OFF, premium, Drive authorized, network allowed by the mode |
| Audio: a copy of each saved recording, uploaded to `BackRecorder/` | `data/cloud/SavedRecordingUploader` | The same conditions, checked by the uploader itself |
| File metadata: staged segment file names, `segment_<timestamp>_<id>.m4a`, which carry the recording time; a saved recording's display name (sanitized); and a per-upload random id in `appProperties` | `DriveCloudStorage` | As above |

## Handled by Google Play, not by the app

| Data | Code |
| ---- | ---- |
| Purchases and subscription status | `data/billing/PlayBillingRepository`. Play runs the purchase sheet. The app reads entitlement and acknowledges purchases, and keeps no payment data. |

## Stays on the device

| Data | Where |
| ---- | ---- |
| Audio recordings and waveforms | `cacheDir` (`SegmentManager`), pruned to the newest 24 hours of recorded audio, and nothing older than 72 hours (#239). A saved recording goes to the location the user picks in the system file picker. |
| Segment index | Room database (`di/AppModule`) |
| Settings, consent choices, the pinned Drive account id and email | DataStore `app_preferences` (`AppPreferences`, `ConsentRepository`). The account id and email are read from Drive's `about.get` to detect an account switch, and are never sent to the developer or Firebase (Android Auto Backup may include them in the user's own Google account backup, below). |
| A redeemed complimentary code's digest | DataStore (`ComplimentaryAccessStore`) |

`android:allowBackup="true"` with no backup rules: Android Auto Backup may copy the app's files, databases and DataStore to the user's Google account. `cacheDir`, and so the recordings, is never part of that backup.

## Permissions

`RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `RECEIVE_BOOT_COMPLETED`, `POST_NOTIFICATIONS`, `INTERNET`, `ACCESS_NETWORK_STATE` and `WAKE_LOCK` are declared in `app/src/main/AndroidManifest.xml`. `com.android.vending.BILLING` is merged in from Play Billing. `com.google.android.gms.permission.AD_ID` is not: it came from the Firebase Analytics SDK, removed in #204. The release build's merged manifest (`app/build/intermediates/merged_manifest/release/`) is the authority on what else libraries merge in.
