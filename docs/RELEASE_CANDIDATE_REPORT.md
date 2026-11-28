# Disky v2.2.0 — Release Candidate Report

**Repository:** `https://github.com/annguyen2k8/disky`  
**Branch:** `master`  
**Baseline Commit:** `a1ea84e` (plus RC documentation & verification script)  
**Target Version:** `2.2.0` (`versionCode = 15`, `applicationId = de.felixnuesse.disky`)  
**Final Status:** **`BLOCKED BY MAINTAINER PREREQUISITES`**

---

## 1. Release Highlights

Disky `2.2.0` (fork release candidate) delivers comprehensive scanning throughput optimizations, concurrency/cancellation correctness fixes, multi-layer caching, lifecycle hardening, and a credential-safe release signing workflow while maintaining 100% public API and data schema compatibility.

See [CHANGELOG.md](../CHANGELOG.md) for the full release notes.

### Key Engineering Improvements
- **Scanning Performance:** NIO `Files.newDirectoryStream` + `BasicFileAttributes` traversal, direct `Path` propagation (eliminating $O(\text{depth})$ `getParentPath()` allocations), lazy `Uri` construction, batched per-directory progress updates, and concurrent overlap of `AppScanner` (`StorageStatsManager` Binder IPC) with `FsScanner` (filesystem I/O).
- **Correctness & Concurrency:** Fixed premature `executor.shutdown()` subtree loss via `AtomicInteger` + `CountDownLatch`; added cooperative cancellation across `ScanService`/`Scanner`/`FsScanner`/`AppScanner`; added POSIX `fileKey()` + `toRealPath()` symlink cycle protection; made `UpdateCallback` thread-safe with CAS throttling; removed Main-Thread full-tree JSON serialization.
- **Caching Architecture:** Added `VolumeSnapshotCache` (bounded LRU + TTL + invalidation on manual reload/`DeleteDialog`), coroutine-cancellable `SingleFlightDeduplicator` (`executeSuspend()`), and non-blocking `AppMetadataCache` (async single-flight loading, `onTrimMemory()` eviction, `ACTION_PACKAGE_*` invalidation, and `RecyclerViewAdapter` recycling guards).
- **Lifecycle & Release Engineering:** Replaced dynamic `BroadcastReceiver` leak in `NotificationUtils` with manifest-declared `ErrorCopyReceiver`; suppressed `SCAN_ABORTED` flicker during rapid scan restarts; gated `DEBUG` file logging behind `BuildConfig.DEBUG`; added credential-safe release signing in `app/build.gradle.kts` and `scripts/verify-release-apk.sh`.

---

## 2. Release Regression & Build Verification

Executed on Android 16 (SDK 36) Termux ARM64 (`OpenJDK 21.0.13.1`, `Gradle 8.13`, `AGP 8.11.0`, `Kotlin 2.2.0`):

```bash
ANDROID_HOME=/data/data/com.termux/files/home/.android-sdk bash ./gradlew \
  testDebugUnitTest --rerun-tasks lintDebug assembleRelease -PallowUnsignedRelease=true \
  --offline --no-daemon -Pandroid.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
```

| Check | Outcome | Evidence |
| :--- | :---: | :--- |
| **Complete Gradle Build + Test + Lint Run** | **PASS** | `BUILD SUCCESSFUL in 6m 23s` (`81 actionable tasks: 81 executed`) |
| **JVM Unit, Concurrency, Cache, Hardening & Signing Suite** | **PASS** | `22/22` tests passed (`0` failures, `0` errors, `0` skipped) across 8 test classes (`ExampleUnitTest`, `Phase1ConcurrencyTest`, `Phase2OptimizationTest`, `Phase3CacheTest`, `Phase1HardeningTest`, `Phase2HardeningTest`, `ReleaseSigningConfigTest`, `ScannerBenchmarkTest`) |
| **Android Debug Lint (`lintDebug`)** | **PASS** | `0` Fatal, `0` Error, `74` Warnings (`0` issues in newly added/hardened files) |
| **Android Release Vital Lint (`lintVitalRelease`)** | **PASS** | Passed with `0` fatal errors |
| **Missing / Partial Release Credentials Checks** | **PASS** | `assembleRelease` without credentials exited `1` (`Release signing credentials are missing...`); partial credentials exited `1` (`Incomplete release signing configuration...`) |
| **Release Signing Pipeline Verification (`apksigner`)** | **PASS (Pipeline Only)** | Tested with a disposable ephemeral QA keystore (immediately deleted; never distributed): `apksigner verify --verbose --print-certs` returned `Verifies` (`APK Signature Scheme v3: true`); production keystore remains unprovisioned |
| **Unsigned RC Artifact Verification (`verify-release-apk.sh`)** | **PASS** | Confirmed `de.felixnuesse.disky`, `versionCode=15`, `versionName=2.2.0`, `minSdkVersion=30`, `targetSdkVersion=36`, all 7 hardened classes in DEX, debug APK rejection, and unsigned rejection unless `--allow-unsigned` is passed |
| **Android 16 FUSE Traversal (`/storage/emulated/0/Pictures`)** | **PASS (Termux UID)** | `1,966` files / `156,264,494` bytes matched `Files.walkFileTree` manifest `100%` with `0` errors (`workers=4`: `199.34 ms`) |

### Unsigned Local Release Artifact Metadata
- **Path:** `app/build/outputs/apk/release/disky-release-v2.2.0.apk` (`14M`, built with `-PallowUnsignedRelease=true`)
- **SHA-256 (Unsigned Local Build):** `a2d0b7898c33cda3a3698022881f1d265b57fb04af59189bcb821f3204e8bafd`
- **Notice:** This unsigned artifact **cannot** be installed on Android devices and must not be distributed. Once the maintainer builds with production signing credentials, record the production-signed APK SHA-256 and certificate SHA-256 fingerprint using `scripts/verify-release-apk.sh`.

---

## 3. Upgrade Compatibility Analysis

| Dimension | Assessment | Evidence |
| :--- | :--- | :--- |
| **Package ID (`applicationId`)** | Compatible | Unchanged: `de.felixnuesse.disky` (`app/build.gradle.kts:44`) |
| **`versionCode` Progression** | Compatible with prior versions | Git history: `13` (`2.0.2`) -> `14` (`2.1.0`) -> `15` (`2.2.0`). Upgrades cleanly over `<= 14`; replacing an already-installed `15` requires `-r` or bumping `versionCode` to `16` for store distribution. |
| **Database / Schema Migrations** | No migration needed | Disky uses no Room/SQLite/DataStore databases. Persistent state uses only `IntroPreferences` (`intro_v1_0_0_completed`) and `APP_PREFERENCES` (`APP_PREFERENCE_SORTORDER`, `APP_PREFERENCE_LSW_TYPE`, `APP_PREFERENCE_LSW_TRESHOLD`), Glide disk cache, and WorkManager unique work `"Test Low Storage"`—all unchanged since `7d781c4`. |
| **Signing Identity Compatibility** | Conditional on keystore lineage | Android enforces identical signing certificates for in-place upgrades. An in-place upgrade over an upstream `newhinton/disky` build requires upstream's signing key (otherwise users must uninstall first). Future releases of this fork will upgrade in-place once signed consistently with `annguyen2k8`'s production keystore. |
| **On-Device Upgrade Test** | **BLOCKED** | Not device-tested (`adb` unavailable and production keystore not provisioned). |

---

## 4. Installation Requirements & Known Limitations

- **Supported OS:** Android 11+ (`minSdk = 30`, `targetSdk = 36`).
- **Required / Optional Permissions:** `MANAGE_EXTERNAL_STORAGE` (required for filesystem scanning), `PACKAGE_USAGE_STATS` (required for `AppScanner`), `POST_NOTIFICATIONS` (Android 13+ foreground scan & low-storage notifications).
- **Known Limitations:**
  - `isMinifyEnabled = false` remains disabled in `app/build.gradle.kts` until a minified release build can be verified on a physical device.
  - On-device APK integration QA (`AppScanner` Binder IPC, `ScanService` foreground notifications, `RecyclerView` `dumpsys gfxinfo`, `onTrimMemory()`, `ACTION_PACKAGE_*` broadcasts, and upgrade installation) could not be executed in Termux due to missing `adb`/`dumpsys` and Termux UID `pm` SELinux restrictions.

---

## 5. Production Signing & Verification Workflow

See [RELEASE_SIGNING.md](RELEASE_SIGNING.md) for the complete keystore generation, offline backup, key rotation, and CI/local signing guide. Quick verification commands for the maintainer:

```bash
# 1. Build signed production APK (using env vars or ~/.gradle/gradle.properties)
export DISKY_RELEASE_STORE_FILE="/secure/path/disky-release.p12"
export DISKY_RELEASE_STORE_PASSWORD="<store-password>"
export DISKY_RELEASE_KEY_ALIAS="disky_release"
export DISKY_RELEASE_KEY_PASSWORD="<key-password>"
./gradlew assembleRelease

# 2. Verify cryptographic signature, certificate fingerprint, badging, DEX, and SHA-256
bash scripts/verify-release-apk.sh app/build/outputs/apk/release/disky-release-v2.2.0.apk

# 3. Install and verify on an ADB-connected Android 16 device (plus upgrade over v2.1.0 if available)
adb install -r app/build/outputs/apk/release/disky-release-v2.2.0.apk
adb shell appops set de.felixnuesse.disky GET_USAGE_STATS allow
adb shell appops set de.felixnuesse.disky MANAGE_EXTERNAL_STORAGE allow
adb shell am start -W -n de.felixnuesse.disky/.MainActivity
```

---

## 6. Independent Release Readiness Assessment

| Dimension | Status | Rationale |
| :--- | :---: | :--- |
| **1. Source Code Readiness** | **READY** | All P0, P1, and P2 performance, concurrency, caching, and lifecycle findings resolved; public APIs preserved. |
| **2. Regression Test Readiness** | **READY** | `22/22` JVM tests pass on `--rerun-tasks`; `lintDebug` (`0` errors) and `lintVitalRelease` pass. |
| **3. Release Build Readiness** | **READY** | Reproducible Gradle release configuration (`app/build.gradle.kts`), ProGuard rules (`app/proguard-rules.pro`), and `scripts/verify-release-apk.sh` verified. |
| **4. Production Signing Readiness** | **BLOCKED (PREREQUISITE)** | Workflow is ready and verified with an ephemeral QA keystore, but no production keystore/credentials exist in this environment. |
| **5. APK Integrity** | **READY (CODE) / UNSIGNED** | Manifest, permissions, version metadata (`15` / `2.2.0`), and all hardened DEX classes verified; awaits maintainer production signature. |
| **6. Android Installation Readiness** | **BLOCKED** | `adb` unavailable and `pm` blocked in Termux; unsigned APK cannot install on Android. |
| **7. Upgrade Compatibility** | **READY (SCHEMA) / UNVERIFIED (DEVICE)** | Zero database migrations needed (`SharedPreferences` unchanged); live upgrade test requires signed APK + predecessor on device. |
| **8. Documentation Readiness** | **READY** | English-only audit, hardening, QA, signing, changelog, and RC reports complete. |

### **Final Status: `BLOCKED BY MAINTAINER PREREQUISITES`**

The codebase, regression suite, build configuration, and release tooling are ready for Release Candidate signing and acceptance testing, but production release cannot proceed until the maintainer:
1. Generates/provisions the production release keystore and builds the production-signed `disky-release-v2.2.0.apk` using [RELEASE_SIGNING.md](RELEASE_SIGNING.md).
2. Executes the **BLOCKED** on-device Android 16 installation, upgrade compatibility, `AppScanner` Binder IPC, `ScanService`, and `dumpsys gfxinfo` acceptance tests documented in [FINAL_ANDROID_QA_REPORT.md](FINAL_ANDROID_QA_REPORT.md).

---

## 7. Post-Acceptance Engineering Update

- Enhanced `scripts/verify-release-apk.sh` to enforce `application-debuggable` rejection, manifest XML verification for `ScanService`/`ErrorCopyReceiver`, and zero bundled credential files inside the APK zip.
- Added [ReleaseAcceptanceTest.kt](../app/src/test/java/de/felixnuesse/disky/ReleaseAcceptanceTest.kt) (bringing JVM regression coverage to `26/26` passing tests across 9 classes) and [DiskyHardeningInstrumentedTest.kt](../app/src/androidTest/java/de/felixnuesse/disky/DiskyHardeningInstrumentedTest.kt) (verified compilable via `assembleDebugAndroidTest`).
- Published the consolidated acceptance evidence matrix in [FINAL_RELEASE_ACCEPTANCE_REPORT.md](FINAL_RELEASE_ACCEPTANCE_REPORT.md); final verdict remains **`BLOCKED BY MAINTAINER PREREQUISITES`**.

---

## 8. Private Fork Signing Update

- Dedicated private PKCS12 signing keystore provisioned outside Git (`~/.android/keystores/disky-private-release.p12`; cert SHA-256 `b83f8a5475177269d4e461e0640e6d49dc87ecf299f9345c65a7d1f8d69026aa`).
- Signed release APK built and verified (`14,350,997` bytes, SHA-256 `79565b461f2d21deabc0ad648b03c6e1abcf719f83607880b2735feef2059afc`, APK Signature Scheme v3) and copied to `/storage/emulated/0/Download/Disky-v2.2.0.apk`.
- Updated RC status: **`READY FOR RELEASE CANDIDATE TESTING`** (awaiting manual installation and device acceptance testing of `Disky-v2.2.0.apk` on the device).
