# Disky — Final Android 16 Release APK QA Report

**Repository:** `https://github.com/annguyen2k8/disky`  
**Branch:** `master`  
**Build Commit:** `91f4f0f` (source code identical to `5e30c51`; `91f4f0f` added documentation only)  
**Target Platform:** Android 16 / SDK 36 (`minSdk = 30`, `targetSdk = 36`)  
**QA Type:** Release APK Verification, Integration & Runtime Validation  
**Final Verdict:** **CONDITIONAL PASS**

---

## 1. Test Environment

Environment detection was performed prior to planning device tests:

| Capability / Tool | Detected State | Impact on QA Execution |
| :--- | :--- | :--- |
| **Host OS / Architecture** | Android 16 (SDK 36), Termux ARM64 (`aarch64`) userland | Enables real Android 16 kernel + `/storage/emulated/0` FUSE filesystem checks via Termux UID, and JVM/Gradle builds. |
| **ADB (`adb`)** | **Unavailable** (`adb` absent from `PATH`; `.android-sdk/platform-tools/adb` is non-ARM64 ELF -> `Exec format error`) | Blocks APK push/install over ADB, `connectedAndroidTest`, `logcat`, and `adb shell` commands. |
| **Package Manager (`pm`)** | **Blocked by SELinux/UID permissions** (`cmd: Failure calling service package: Failed transaction (2147483646)`) | Blocks querying installed packages, installing APK from shell, and toggling package state from Termux UID. |
| **`dumpsys`** | **Unavailable** (`command not found`) | Blocks `dumpsys gfxinfo`, `dumpsys meminfo`, and `dumpsys activity services`. |
| **APK Tooling (`aapt2`, `apksigner.jar`)** | **Available** (`/data/data/com.termux/files/usr/bin/aapt2`, `.android-sdk/build-tools/35.0.0/lib/apksigner.jar`) | Enables full offline APK badging, manifest XML tree, permission, DEX class presence, and signature verification. |
| **Gradle / OpenJDK** | Gradle `8.13`, OpenJDK `21.0.13.1`, AGP `8.11.0`, Kotlin `2.2.0` | Enables full JVM regression tests, Android Lint (`lintDebug`, `lintVitalRelease`), and `assembleRelease` / `assembleDebug`. |

---

## 2. APK Identity and Integrity

Inspected `app/build/outputs/apk/release/disky-release-v2.2.0.apk` rebuilt during `--rerun-tasks` at commit `91f4f0f` (alongside `app/build/outputs/apk/debug/app-debug.apk`):

| Check | Evidence | Status |
| :--- | :--- | :---: |
| **Release APK Artifact Exists** | `app/build/outputs/apk/release/disky-release-v2.2.0.apk` (`14M`, built at `91f4f0f`) | **PASS** |
| **Release APK SHA-256** | `de27686fd15e20299a6032b9a2929d1d3caf7c2949823045177aab752f6e3b0e` (pre-re-run `5e30c51` artifact was `52aceda3cc711c192566da2957c90ffbb32344d3edb0dea98993700ef35f7c62`; debug APK SHA-256: `16befbe7a0283c8e2bc4374ed2c499d2515e10dbd7012e3dd7015e96c004a1ad`) | **PASS** |
| **Package ID & Version** | `aapt2 dump badging`: `package: name='de.felixnuesse.disky' versionCode='15' versionName='2.2.0' minSdkVersion:'30' targetSdkVersion:'36' compileSdkVersion='36'` | **PASS** |
| **Manifest Permissions & Components** | `aapt2 dump permissions` & `xmltree`: `QUERY_ALL_PACKAGES`, `PACKAGE_USAGE_STATS`, `MANAGE_EXTERNAL_STORAGE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `ScanService` (`foregroundServiceType=0x1`, `exported=false`), `ErrorCopyReceiver` (`exported=false`, `ACTION_COPY_ERROR`) | **PASS** |
| **Hardened Classes in Release DEX** | `zipfile` scan across `classes*.dex`: `ErrorCopyReceiver`, `ScanService`, `AppMetadataCache`, `SingleFlightDeduplicator`, `VolumeSnapshotCache`, `FullyMulticoreFsScanner`, and `ScanConfig` all `present_in_dex=True` | **PASS** |
| **Release APK Signature (`apksigner.jar`)** | `apksigner.jar verify --verbose --print-certs disky-release-v2.2.0.apk` -> `DOES NOT VERIFY` / `ERROR: Missing META-INF/MANIFEST.MF` (no `signingConfigs.release` in `app/build.gradle.kts`) | **FAIL** |
| **Debug APK Signature (`apksigner.jar`)** | `apksigner.jar verify app-debug.apk` -> `Verifies` (APK Signature Scheme v2, `CN=Android Debug`, cert SHA-256 `72863a03b86058c48d088368e791e3d5dc261d14325fb9e3a2f82402359e3a85`) | **PASS** |

> **Critical Finding (Release Signing):** `disky-release-v2.2.0.apk` is **unsigned** because `app/build.gradle.kts` defines no release `signingConfig`. Android 16 rejects unsigned APKs (`INSTALL_PARSE_FAILED_NO_CERTIFICATES`). Sign the APK with a release keystore via `apksigner sign` before device installation.

---

## 3. Installation and Startup Results

| Test Case | Result | Details & Blocker |
| :--- | :---: | :--- |
| **Release APK Signing Gate** | **FAIL** | Unsigned `disky-release-v2.2.0.apk` cannot be installed without release signing (`Missing META-INF/MANIFEST.MF`). |
| **Release APK Installation on Android 16** | **BLOCKED** | Blocked by missing `adb` and unprivileged `pm` (`Failed transaction (2147483646)`). |
| **Cold Launch & Intro/MainActivity Startup** | **BLOCKED** | Cannot launch installed APK from Termux UID. |
| **Runtime Permission Grant (`MANAGE_EXTERNAL_STORAGE`, `PACKAGE_USAGE_STATS`, `POST_NOTIFICATIONS`)** | **BLOCKED** | Requires `adb shell appops set` / Android Settings UI on device. |

**Reproducible Manual Commands (Workstation with `adb`):**
```bash
# 1. Sign release APK with release keystore
apksigner sign --ks release.keystore --out disky-release-v2.2.0-signed.apk \
  app/build/outputs/apk/release/disky-release-v2.2.0.apk
apksigner verify --verbose disky-release-v2.2.0-signed.apk

# 2. Install & grant required permissions on Android 16 device
adb install -r disky-release-v2.2.0-signed.apk
adb shell appops set de.felixnuesse.disky GET_USAGE_STATS allow
adb shell appops set de.felixnuesse.disky MANAGE_EXTERNAL_STORAGE allow
adb shell pm grant de.felixnuesse.disky android.permission.POST_NOTIFICATIONS

# 3. Verify clean startup and monitor logcat for crashes/exceptions
adb logcat -c
adb shell am start -W -n de.felixnuesse.disky/.MainActivity
adb logcat -d -s AndroidRuntime:E ScanService:* MainActivity:*
```

---

## 4. AppScanner & Binder IPC

| Test Case | Result | Details |
| :--- | :---: | :--- |
| **FUSE `/storage/emulated/0` Traversal Correctness (Termux Android 16 Userland)** | **PASS** | Executed `FuseValidationHarness` on `/storage/emulated/0/Pictures` (`1,966` files, `156,264,494` bytes): `100%` match vs `Files.walkFileTree` manifest, `0` errors; `workers=4` (`199.34 ms`) > `workers=8` (`202.32 ms`) > `workers=2` (`229.19 ms`) > `workers=1` (`430.48 ms`). *(Note: Executed via Termux storage permissions, not inside installed APK process.)* |
| **Live `StorageStatsManager.queryStatsForPackage` Binder IPC** | **BLOCKED** | Requires `PACKAGE_USAGE_STATS` inside installed Android app process. |
| **On-Device `AppMetadataCache` Async Load & `onBindViewHolder()` Main-Thread Check** | **BLOCKED** | Core async deduplication, placeholder binding, and `boundPackageName` safety verified by JVM tests/inspection (`Phase1HardeningTest`); live `StrictMode` / Main-Thread Binder IPC trace requires installed APK on device. |

**Reproducible Manual Commands:**
```bash
# Enable StrictMode/logcat observation and open Apps folder on device
adb logcat -c
adb shell am start -n de.felixnuesse.disky/.MainActivity
# Tap "Apps" collection in UI, scroll rapidly, and inspect ScanService/AppScanner timings:
adb logcat -d | grep -E "AppScanner|Scannertime|StrictMode|Choreographer"
```

---

## 5. ScanService Lifecycle

| Test Case | Result | Details |
| :--- | :---: | :--- |
| **Foreground Service Manifest Declaration (`dataSync`)** | **PASS** | `aapt2 dump xmltree` confirmed `ScanService` with `exported=false` and `foregroundServiceType=0x00000001`. |
| **Outcome State Machine (`COMPLETED` / `ABORTED` / `SUPERSEDED`)** | **PASS** | Verified in `Phase2HardeningTest` (`scanService_resolveScanOutcome_suppressesAbortedWhenSuperseded`). |
| **Live Foreground Notification Creation, Progress, Rapid Restart, Background/Foreground, & Cleanup** | **BLOCKED** | Requires installed APK and `adb` / `dumpsys activity services` + `dumpsys notification`. |

**Reproducible Manual Commands:**
```bash
# Trigger rapid restarts via UI Reload button while monitoring ScanService & notifications
adb logcat -c
# Tap Reload 3x within 1 second in Disky UI, then inspect:
adb shell dumpsys activity services de.felixnuesse.disky
adb shell dumpsys notification --noredact | grep -A 15 "de.felixnuesse.disky"
adb logcat -d | grep -E "ScanService|SCAN_ABORTED|SCAN_COMPLETE|superseded"
```

---

## 6. RecyclerView Performance

| Test Case | Result | Details |
| :--- | :---: | :--- |
| **Adapter Reuse & Placeholder Binding Inspection** | **PASS** | Inspected `MainActivity.showFolder()` and `RecyclerViewAdapter`: reuses `LinearLayoutManager`/`RecyclerViewAdapter`, binds deterministic placeholder before `AppMetadataCache.loadAsync()`, guards recycled holders with `boundPackageName`. |
| **Live `dumpsys gfxinfo` Frame Timing & Janky Frame Distribution** | **BLOCKED** | `dumpsys` unavailable in Termux and APK not installed. No smooth-scrolling claim is made without device `gfxinfo` output. |

**Reproducible Manual Commands:**
```bash
adb shell dumpsys gfxinfo de.felixnuesse.disky reset
# Scroll Apps list and a large folder (>1,000 entries) up and down for 10 seconds
adb shell dumpsys gfxinfo de.felixnuesse.disky framestats
```

---

## 7. Memory & Cache Lifecycle

| Test Case | Result | Details |
| :--- | :---: | :--- |
| **JVM `VolumeSnapshotCache`, `SingleFlightDeduplicator`, & `AppMetadataCache` Trimming/Eviction** | **PASS** | `Phase3CacheTest` (`3/3`), `Phase1HardeningTest` (`5/5`), and `AdversarialAuditHarness` (`concurrentErrors=0`, `inFlightAfterFail=0`) passed. |
| **Live Device `onTrimMemory()` & `dumpsys meminfo` Under Large Scan** | **BLOCKED** | Requires installed APK and `adb shell am send-trim-memory` + `dumpsys meminfo`. |

**Reproducible Manual Commands:**
```bash
adb shell dumpsys meminfo de.felixnuesse.disky
adb shell am send-trim-memory de.felixnuesse.disky RUNNING_LOW
adb shell dumpsys meminfo de.felixnuesse.disky
adb shell am send-trim-memory de.felixnuesse.disky RUNNING_CRITICAL
adb shell dumpsys meminfo de.felixnuesse.disky
```

---

## 8. BroadcastReceiver Validation

| Test Case | Result | Details |
| :--- | :---: | :--- |
| **`ErrorCopyReceiver` Manifest Registration & Contract** | **PASS** | Confirmed in release APK manifest (`de.felixnuesse.disky.background.ErrorCopyReceiver`, `exported=false`, action `de.felixnuesse.disky.background.ACTION_COPY_ERROR`); `Phase2HardeningTest` verified intent constants. |
| **Live `ACTION_PACKAGE_ADDED` / `REMOVED` / `CHANGED` Delivery & Cache Invalidation** | **BLOCKED** | Requires installed APK and `adb install` / `adb shell pm disable-user` / `adb uninstall` on a controlled test package. |
| **Live `ErrorCopyReceiver` Clipboard Action Execution** | **BLOCKED** | Requires triggering an error notification in installed APK and tapping Copy. |

**Reproducible Manual Commands:**
```bash
# Install and toggle a controlled dummy test package while Disky is open in Apps view
adb install test-dummy-app.apk
adb shell pm disable-user --user 0 com.example.dummy
adb shell pm enable com.example.dummy
adb uninstall com.example.dummy
```

---

## 9. Regression Results

Executed full build, JVM regression suite, Android Lint, and release APK packaging at `91f4f0f`:

```bash
ANDROID_HOME=/data/data/com.termux/files/home/.android-sdk bash ./gradlew \
  testDebugUnitTest --rerun-tasks lintDebug assembleRelease --no-daemon \
  -Pandroid.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

| Verification Suite | Outcome | Details |
| :--- | :---: | :--- |
| **Gradle Full Run** | **PASS** | `BUILD SUCCESSFUL in 6m 40s` (`81 actionable tasks: 81 executed`) |
| **JVM Unit, Concurrency, Cache & Hardening Suite** | **PASS** | `19/19` tests passed (`0` failures, `0` errors, `0` skipped) across `ExampleUnitTest` (1), `Phase1ConcurrencyTest` (3), `Phase2OptimizationTest` (3), `Phase3CacheTest` (3), `Phase1HardeningTest` (5), `Phase2HardeningTest` (3), `ScannerBenchmarkTest` (1). |
| **Android Debug Lint (`lintDebug`)** | **PASS** | `app/build/reports/lint-results-debug.xml`: `0` Fatal, `0` Error, `74` Warnings (`0` findings in newly hardened scanner/cache/service files; 5 pre-existing `UseKtx`/`SetTextI18n` warnings in `RecyclerViewAdapter.kt`). |
| **Android Release Vital Lint (`lintVitalRelease`)** | **PASS** | Passed with 0 fatal errors. |
| **Release APK Packaging (`assembleRelease`)** | **PASS** | Generated `disky-release-v2.2.0.apk` (`14M`). *(Unsigned; see Section 2.)* |

---

## 10. Outstanding Issues

| ID | Severity | Component | Description | Remediation |
| :--- | :---: | :--- | :--- | :--- |
| **QA-1** | **P1 (Release Blocker)** | `app/build.gradle.kts` / CI Release Signing | `disky-release-v2.2.0.apk` is unsigned (`apksigner verify` fails with `Missing META-INF/MANIFEST.MF`). Unsigned release APKs cannot be installed on Android 16. | Sign `disky-release-v2.2.0.apk` via `apksigner sign` or configure CI/local `signingConfigs.release` via env/keystore properties (never commit secrets). |
| **QA-2** | **P1 (Validation Gap)** | On-device APK QA (`adb` / Android Studio) | Live APK tests for installation, startup, `AppScanner` Binder IPC, `ScanService` foreground notifications, `dumpsys gfxinfo`, `onTrimMemory()`, and `ACTION_PACKAGE_*` broadcasts are **BLOCKED** in Termux due to missing `adb`/`dumpsys` and SELinux UID restrictions. | Run the reproducible `adb` QA checklist in Sections 3–8 on an Android 16 device connected to an ADB workstation. |
| **QA-3** | **P2** | `app/build.gradle.kts:30` | `isMinifyEnabled = false` remains disabled pending live device smoke testing of R8 rules in `app/proguard-rules.pro`. | Enable and verify R8 release APK on a live Android device before shipping minified builds. |

---

## 11. Final Release Readiness Verdict

**Verdict: `CONDITIONAL PASS`**

- **Verified Ready:** All `19/19` JVM unit/concurrency/cache/hardening tests pass on `--rerun-tasks`, `lintDebug` (`0` errors) and `lintVitalRelease` pass, `assembleRelease` builds `disky-release-v2.2.0.apk` cleanly with all hardened classes verified in DEX and manifest, and real Android 16 FUSE traversal on `/storage/emulated/0/Pictures` (`1,966` files / `156.26 MB`) matches the independent filesystem manifest `100%` with `0` errors.
- **Conditions Required Before Release:**
  1. Sign `disky-release-v2.2.0.apk` with a release certificate (`QA-1`).
  2. Execute the **BLOCKED** on-device `adb` integration QA tests (Sections 3–8) on an Android 16 device (`QA-2`), verifying `AppScanner` Binder IPC, `ScanService` foreground lifecycle, `dumpsys gfxinfo` frame timing, `onTrimMemory()`, and `ACTION_PACKAGE_*` broadcasts.

---

## 12. Release Signing Remediation & Re-Verification

Following the QA finding (`QA-1`: unsigned `disky-release-v2.2.0.apk`), secure release signing configuration was implemented in `app/build.gradle.kts` and `.gitignore` (see [RELEASE_SIGNING.md](RELEASE_SIGNING.md)).

### 12.1. Signing Root Cause & Configuration
- **Root Cause:** `app/build.gradle.kts` (`buildTypes.release`) lacked a `signingConfig`, causing `assembleRelease` to emit an unsigned APK (`Missing META-INF/MANIFEST.MF`).
- **Configuration Implemented:**
  - Reads `DISKY_RELEASE_STORE_FILE`, `DISKY_RELEASE_STORE_PASSWORD`, `DISKY_RELEASE_KEY_ALIAS`, and `DISKY_RELEASE_KEY_PASSWORD` from Gradle properties or environment variables.
  - Fails clearly on partial credentials (`Incomplete release signing configuration`) or missing credentials during release packaging (`Release signing credentials are missing`), without falling back to debug signing.
  - Preserves `assembleDebug`, `testDebugUnitTest`, `lint`, and explicit unsigned builds (`-PallowUnsignedRelease=true`).
  - Added keystore/credential ignore rules (`*.keystore`, `*.jks`, `*.p12`, `*.pfx`, `signing.properties`, `keystore.properties`) to `.gitignore`.

### 12.2. Signing & Verification Matrix

| Scenario / Check | Evidence | Status |
| :--- | :--- | :---: |
| **Missing Release Credentials (`assembleRelease`)** | Exited `1` with clear `GradleException` naming required properties and `-PallowUnsignedRelease=true` escape hatch | **PASS** |
| **Partial Credentials (`-PDISKY_RELEASE_STORE_FILE=...` only)** | Exited `1` (`Incomplete release signing configuration. Missing required properties or environment variables: ...`); no secret values logged | **PASS** |
| **JVM Tests + Lint Without Release Credentials (`testDebugUnitTest --rerun-tasks lintDebug`)** | `BUILD SUCCESSFUL in 4m 17s` (`EXIT_3=0`), including `ReleaseSigningConfigTest` | **PASS** |
| **Explicit Unsigned Build (`-PallowUnsignedRelease=true assembleRelease`)** | `BUILD SUCCESSFUL in 1m 5s` (`EXIT_5=0`) | **PASS** |
| **Release Signing Pipeline (`apksigner verify --verbose --print-certs`)** | Tested with an ephemeral PKCS12 QA-verification keystore (`CN=Disky QA Verification Only, O=Disky QA, C=US`, deleted immediately after verification): `Verifies`, `APK Signature Scheme v3: true`, RSA 2048; `aapt2` confirmed `de.felixnuesse.disky` (`versionCode=15`, `versionName=2.2.0`, `minSdk=30`, `targetSdk=36`); all hardened classes `present_in_dex=True`; signed test APK SHA-256 `7773ccd4c64e3170bd1018d070aa0a91bf7d6d79a6e6f8bd389941b7481b12dd` | **PASS (Pipeline Verified)** |
| **Production Keystore Provisioning** | No production release keystore exists in this environment (none invented/generated per security policy). Ephemeral QA certificate SHA-256 digest: `6bbc3d23e7dda34812f101c5c9e18d2cebfe3ad826ef04b1cf62692293f7d961` *(QA-only, deleted — replace with production cert fingerprint once maintainer provisions real keystore)* | **PENDING MAINTAINER KEY** |
| **Device Installation & Upgrade Compatibility (`adb install -r`)** | `adb` unavailable and `pm` blocked by Termux UID (`Failed transaction (2147483646)`) | **BLOCKED** |

### 12.3. Updated Verdict & Remaining Limitations
- **Updated Verdict:** **`CONDITIONAL PASS`** (`QA-1` release signing pipeline defect is resolved and verified; production readiness remains conditional on (1) maintainer provisioning a real production keystore using [RELEASE_SIGNING.md](RELEASE_SIGNING.md), and (2) executing the **BLOCKED** `adb` installation, upgrade, Binder IPC, `ScanService`, and `dumpsys gfxinfo` checks on an Android 16 device).

---

## 13. Release Candidate Engineering Check (`a1ea84e` -> RC)

- Added `scripts/verify-release-apk.sh` for reproducible validation of release APK identity, DEX contents, and signature state (rejects debug APKs and unsigned release APKs unless `--allow-unsigned` is passed).
- Added [CHANGELOG.md](../CHANGELOG.md), expanded [RELEASE_SIGNING.md](RELEASE_SIGNING.md) with backup/recovery/rotation procedures, and compiled the final readiness matrix in [RELEASE_CANDIDATE_REPORT.md](RELEASE_CANDIDATE_REPORT.md).
- Re-ran `testDebugUnitTest --rerun-tasks lintDebug assembleRelease -PallowUnsignedRelease=true --offline`: `BUILD SUCCESSFUL in 6m 23s` (`22/22` unit tests, `0` lint errors, unsigned RC `disky-release-v2.2.0.apk` SHA-256 `a2d0b7898c33cda3a3698022881f1d265b57fb04af59189bcb821f3204e8bafd`).
- Overall RC release gate status: **`BLOCKED BY MAINTAINER PREREQUISITES`** (pending maintainer production keystore provisioning and on-device `adb` acceptance/upgrade verification).

---

## 14. Final Release Acceptance Alignment

- JVM regression suite expanded to `26/26` passing tests with `ReleaseAcceptanceTest.kt`, and `DiskyHardeningInstrumentedTest.kt` was added and compiled (`assembleDebugAndroidTest`).
- Consolidated `VERIFIED` / `FAILED` / `BLOCKED` / `NOT APPLICABLE` acceptance results and unsigned artifact SHA-256 (`d399aace50cf3ca7bab92e060894700ec124a7f1e698effa6560fbd060e3ab85`) are recorded in [FINAL_RELEASE_ACCEPTANCE_REPORT.md](FINAL_RELEASE_ACCEPTANCE_REPORT.md).

---

## 15. Private Fork Release Signing Update

- Provisioned dedicated private PKCS12 keystore outside Git (`CN=Disky Private Release, O=annguyen2k8, C=VN`, cert SHA-256 `b83f8a5475177269d4e461e0640e6d49dc87ecf299f9345c65a7d1f8d69026aa`).
- Built and verified signed `disky-release-v2.2.0.apk` (`14,350,997` bytes, SHA-256 `79565b461f2d21deabc0ad648b03c6e1abcf719f83607880b2735feef2059afc`) via `scripts/verify-release-apk.sh`, and copied to `/storage/emulated/0/Download/Disky-v2.2.0.apk`.
- Unsigned release safeguards verified intact when signing env vars are unset.
