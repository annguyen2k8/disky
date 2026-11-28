# Disky v2.2.0 — Final Release Acceptance Report

**Repository:** `https://github.com/annguyen2k8/disky`  
**Branch:** `master`  
**Baseline Commit:** `7a6d99d` (plus `ReleaseAcceptanceTest`, `DiskyHardeningInstrumentedTest`, and `verify-release-apk.sh` hardening)  
**Target Version:** `2.2.0` (`versionCode = 15`, `applicationId = de.felixnuesse.disky`)  
**Final Verdict:** **`BLOCKED BY MAINTAINER PREREQUISITES`**

---

## 1. Environment & Capability Audit

Environment inspection prior to acceptance testing confirmed:

| Capability / Resource | Observed State | Impact |
| :--- | :--- | :--- |
| **OS / Kernel / Arch** | `Linux localhost 6.12.30-android16-5-g6e872b4863d6-ab13847919-4k #1 SMP PREEMPT ... aarch64 Android` (Android 16, SDK 36) | Real Android 16 kernel and `/storage/emulated/0` FUSE filesystem accessible from Termux UID. |
| **Build & APK Tooling** | OpenJDK `21.0.13.1`, Gradle `8.13`, AGP `8.11.0`, Kotlin `2.2.0`, `aapt2`, `keytool`, `apksigner.jar` (build-tools `35.0.0`) | Full Gradle build, lint, unit tests, instrumentation APK compilation, and APK/signature inspection execute locally. |
| **Production Keystore / Credentials** | **Absent** (`~/.android/keystores` absent, `~/keystores` absent, `~/.gradle/gradle.properties` absent, `0` `DISKY_RELEASE_*` env vars) | Production-signed APK cannot be built without maintainer credentials (never invented or replaced with ephemeral keys). |
| **ADB / `dumpsys` / `pm`** | `adb`: `MISSING`; `dumpsys`: `MISSING`; `pm path`: `cmd: Failure calling service package: Failed transaction (2147483646)` | Live APK installation, `connectedAndroidTest`, in-place upgrade, `AppScanner` Binder IPC, `dumpsys gfxinfo`, and live system broadcast tests are **BLOCKED**. |

---

## 2. Acceptance Matrix (`VERIFIED` / `FAILED` / `BLOCKED` / `NOT APPLICABLE`)

### 2.1. Production Signing & Build Configuration

| Check | Status | Exact Command / Evidence |
| :--- | :---: | :--- |
| **External Keystore Discovery** | **BLOCKED** | Checked `~/.android/keystores`, `~/keystores`, `~/.gradle/gradle.properties`, `DISKY_RELEASE_*` env vars: none provisioned by maintainer. |
| **Missing Credentials Fail Safely** | **VERIFIED** | `./gradlew assembleRelease` without credentials exited `1` with `Release signing credentials are missing...` (no debug fallback, no credential leakage). |
| **Partial Credentials Fail Safely** | **VERIFIED** | `./gradlew assembleRelease -PDISKY_RELEASE_STORE_FILE=...` exited `1` with `Incomplete release signing configuration. Missing required properties or environment variables: ...`. |
| **Keystore Exclusion in `.gitignore`** | **VERIFIED** | `ReleaseSigningConfigTest`: verified `*.keystore`, `*.jks`, `*.p12`, `*.pfx`, `signing.properties`, `keystore.properties` in `.gitignore`; `0` keystore files in repo. |
| **Explicit Unsigned Build (`-PallowUnsignedRelease=true`)** | **VERIFIED** | `./gradlew ... assembleRelease -PallowUnsignedRelease=true --offline` succeeded (`BUILD SUCCESSFUL`). |
| **Signing Pipeline with Ephemeral QA Keystore** | **VERIFIED** | Tested in `a1ea84e` with disposable PKCS12 keystore (immediately deleted; never distributed): `apksigner verify` passed (`APK Signature Scheme v3: true`, RSA 2048). Ephemeral key is **not** a production identity. |
| **Unsigned Release APK Signature Check (Default Gate)** | **FAILED (Expected Guard)** | `bash scripts/verify-release-apk.sh` on unsigned `disky-release-v2.2.0.apk` exited `1` (`ERROR: Missing META-INF/MANIFEST.MF`). |

### 2.2. Automated Regression, Lint & Artifact Verification

Executed command:
```bash
ANDROID_HOME=/data/data/com.termux/files/home/.android-sdk bash ./gradlew \
  testDebugUnitTest --rerun-tasks lintDebug assembleDebug assembleDebugAndroidTest \
  assembleRelease -PallowUnsignedRelease=true --offline --no-daemon \
  -Pandroid.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

| Check | Status | Observed Evidence |
| :--- | :---: | :--- |
| **Complete Gradle Run** | **VERIFIED** | `BUILD SUCCESSFUL in 7m 35s` (`125 actionable tasks: 125 executed`). |
| **JVM Unit, Concurrency, Cache, Symlink, Signing & Acceptance Suite** | **VERIFIED** | `26/26` tests passed (`0` failures, `0` errors, `0` skipped): `ExampleUnitTest` (1), `Phase1ConcurrencyTest` (3), `Phase1HardeningTest` (5), `Phase2HardeningTest` (3), `Phase2OptimizationTest` (3), `Phase3CacheTest` (3), `ReleaseAcceptanceTest` (4), `ReleaseSigningConfigTest` (3), `ScannerBenchmarkTest` (1). |
| **Android Debug & Release Lint** | **VERIFIED** | `lintDebug`: `0` Fatal, `0` Error, `74` Warnings (`0` in hardened files); `lintVitalRelease`: passed (`0` fatal errors). |
| **Release APK Verification Script (`scripts/verify-release-apk.sh --allow-unsigned`)** | **VERIFIED** | Verified `de.felixnuesse.disky`, `versionCode='15'`, `versionName='2.2.0'`, `minSdkVersion:'30'`, `targetSdkVersion:'36'`, `ScanService` + `ErrorCopyReceiver` in manifest XML, all 7 hardened DEX classes, zero bundled keystores, and rejection of debuggable APKs (`EXIT_DEBUG_REJECT=1`, `EXIT_RENAMED_DEBUGGABLE=1`). |
| **Android Instrumentation Test Compilation (`assembleDebugAndroidTest`)** | **VERIFIED** | Compiled `app-debug-androidTest.apk` containing `ExampleInstrumentedTest` and `DiskyHardeningInstrumentedTest` (`AppMetadataCache`, `UpdateCallback`, `ErrorCopyReceiver`, `FullyMulticoreFsScanner`). |

### 2.3. Android 16 Runtime & Upgrade Compatibility

| Check | Status | Details & Blocker / Evidence |
| :--- | :---: | :--- |
| **Android 16 FUSE Traversal (`/storage/emulated/0/Pictures`)** | **VERIFIED (Termux UID)** | `FuseValidationHarness` scanned `1,966` files / `156,264,494` bytes matching `Files.walkFileTree` manifest `100%`, `0` errors (`workers=4`: `199.34 ms`). *(Executed in Termux userland, not inside installed APK process.)* |
| **Room / SQLite Schema Migration** | **NOT APPLICABLE** | Disky has no Room/SQLite/DataStore databases; only `IntroPreferences` and `APP_PREFERENCES` (`SharedPreferences`) plus WorkManager `"Test Low Storage"`, all unchanged since `7d781c4`. |
| **R8 Release Obfuscation Smoke Test** | **NOT APPLICABLE** | `isMinifyEnabled = false` is intentionally preserved; `app/proguard-rules.pro` keep rules are staged for future R8 opt-in. |
| **Production-Signed APK Installation & Cold Launch** | **BLOCKED** | Requires production keystore + `adb` (currently `adb` missing, `pm` returns `Failed transaction (2147483646)`). |
| **In-Place Upgrade Compatibility (`v2.1.0 -> v2.2.0`)** | **BLOCKED** | Static schema/versionCode (`14 -> 15`) and `applicationId` verified compatible; runtime upgrade requires production-signed APK + installed predecessor via `adb install -r`. |
| **Live `AppScanner` Binder IPC (`StorageStatsManager`)** | **BLOCKED** | Requires `PACKAGE_USAGE_STATS` inside installed APK. |
| **Live `ScanService` Foreground Notification & Rapid Restart** | **BLOCKED** | Requires installed APK + `adb shell dumpsys activity services` / `notification`. |
| **Live `RecyclerView` `dumpsys gfxinfo`** | **BLOCKED** | `dumpsys` unavailable and APK not installed. |
| **Live `onTrimMemory()` & `ACTION_PACKAGE_*` Broadcasts** | **BLOCKED** | Core logic verified in JVM tests and compiled into `DiskyHardeningInstrumentedTest`; live delivery requires `adb` + `connectedAndroidTest`. |

---

## 3. Built Artifact Checksums (Non-Distributable Local Artifacts)

| Artifact | SHA-256 | Signing Status |
| :--- | :--- | :--- |
| `app/build/outputs/apk/debug/app-debug.apk` | `16befbe7a0283c8e2bc4374ed2c499d2515e10dbd7012e3dd7015e96c004a1ad` | Debug-signed (not for release) |
| `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `da13bf66d8df27c0fd17a780200ea2aa68663ab200cf644bdcfb774913a91cc0` | Debug-signed (instrumentation tests) |
| `app/build/outputs/apk/release/disky-release-v2.2.0.apk` | `d399aace50cf3ca7bab92e060894700ec124a7f1e698effa6560fbd060e3ab85` | **Unsigned** (`-PallowUnsignedRelease=true`; do not distribute) |

*Production signing certificate fingerprint:* **Pending maintainer provisioning** (see [RELEASE_SIGNING.md](RELEASE_SIGNING.md)).

---

## 4. Remaining Maintainer Actions

Run these exact steps on an ADB-equipped workstation with the production keystore:

```bash
# 1. Provision production keystore (if not already stored offline) and export credentials
export DISKY_RELEASE_STORE_FILE="/secure/path/disky-release.p12"
export DISKY_RELEASE_STORE_PASSWORD="<store-password>"
export DISKY_RELEASE_KEY_ALIAS="disky_release"
export DISKY_RELEASE_KEY_PASSWORD="<key-password>"

# 2. Build and cryptographically verify production-signed release APK
./gradlew assembleRelease
bash scripts/verify-release-apk.sh app/build/outputs/apk/release/disky-release-v2.2.0.apk

# 3. Run Android instrumentation tests on connected Android 16 device
./gradlew connectedDebugAndroidTest

# 4. Install production APK (and verify upgrade over prior signed build if present)
adb install -r app/build/outputs/apk/release/disky-release-v2.2.0.apk
adb shell appops set de.felixnuesse.disky GET_USAGE_STATS allow
adb shell appops set de.felixnuesse.disky MANAGE_EXTERNAL_STORAGE allow
adb shell pm grant de.felixnuesse.disky android.permission.POST_NOTIFICATIONS
adb shell am start -W -n de.felixnuesse.disky/.MainActivity

# 5. Collect runtime UI, memory, and service acceptance evidence
adb shell dumpsys gfxinfo de.felixnuesse.disky framestats
adb shell dumpsys activity services de.felixnuesse.disky
adb shell am send-trim-memory de.felixnuesse.disky RUNNING_LOW
adb shell dumpsys meminfo de.felixnuesse.disky
adb logcat -d -s AndroidRuntime:E ScanService:* MainActivity:*
```

---

## 5. Final Verdict

**`BLOCKED BY MAINTAINER PREREQUISITES`**

All source-code hardening, unit/concurrency/cache/signing regression tests (`26/26`), Android Lint (`0` errors), debug/instrumentation/unsigned-release builds, APK verification tooling, and release documentation are complete and verified. Production release remains blocked strictly on (1) maintainer provisioning of the production signing keystore and (2) execution of the `adb` device acceptance and upgrade tests above.

---

## 6. Post-Signing Private Release Update

Following uninstallation of the upstream F-Droid build, a dedicated private PKCS12 release keystore (`RSA 4096-bit`, alias `disky_release`) was provisioned strictly outside Git under `~/.android/keystores/` (`chmod 700` dir, `chmod 600` files, credentials isolated in `~/.android/keystores/disky-signing.env`).

| Check | Status | Observed Evidence |
| :--- | :---: | :--- |
| **Private Production Keystore Provisioning** | **VERIFIED** | Created outside Git (`~/.android/keystores/disky-private-release.p12`); `0` keystores or credentials in repository. |
| **Signed `assembleRelease` Build** | **VERIFIED** | `BUILD SUCCESSFUL in 1m 14s`; produced `disky-release-v2.2.0.apk` (`14,350,997` bytes). |
| **Cryptographic Signature (`apksigner verify --verbose --print-certs`)** | **VERIFIED** | `Verifies`, `APK Signature Scheme v3: true`, RSA 4096-bit, `CN=Disky Private Release, O=annguyen2k8, C=VN`, cert SHA-256 `b83f8a5475177269d4e461e0640e6d49dc87ecf299f9345c65a7d1f8d69026aa`. |
| **Release Script & Archive Integrity** | **VERIFIED** | `scripts/verify-release-apk.sh` passed (`de.felixnuesse.disky`, `versionCode=15`, `versionName=2.2.0`, `minSdk=30`, `targetSdk=36`, all 7 hardened DEX classes, zero bundled credentials); `unzip -t` reported `No errors detected`. |
| **Unsigned Safeguard Preservation** | **VERIFIED** | Running `./gradlew assembleRelease --offline` without sourcing `disky-signing.env` failed cleanly (`SAFEGUARD_ENFORCED=true`). |
| **Copy to `/storage/emulated/0/Download/Disky-v2.2.0.apk`** | **VERIFIED** | `14,350,997` bytes; SHA-256 matches build artifact identically (`79565b461f2d21deabc0ad648b03c6e1abcf719f83607880b2735feef2059afc`); `apksigner verify` passed directly on `/storage/emulated/0/Download/Disky-v2.2.0.apk`. |
| **Interactive APK Installation & Runtime Device QA** | **BLOCKED (Manual User Install Pending)** | `adb` and `dumpsys` unavailable in Termux (`pm` blocked by UID permissions). Ready for manual user tap-to-install from `/storage/emulated/0/Download/Disky-v2.2.0.apk`. |

**Updated Status:** **`READY FOR RELEASE CANDIDATE TESTING`** — The private `v2.2.0` APK is cryptographically signed, verified, and staged at `/storage/emulated/0/Download/Disky-v2.2.0.apk` for manual installation and live Android 16 acceptance testing by the user.
