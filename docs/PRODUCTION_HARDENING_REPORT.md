# Disky — Production Hardening Report

**Repository:** `https://github.com/annguyen2k8/disky`  
**Branch:** `master`  
**Baseline:** `fb768ca` (`PRODUCTION_READINESS_AUDIT.md`)  
**Hardening Commits:** `27c5b37` (Phase 1), `ccfccca` (in-flight ordering race fix), `5e30c51` (Phase 2)  
**Final Verdict:** **CONDITIONAL PASS**

---

## 1. Resolved Findings Summary

All documented **P1** and **P2** findings from `docs/PRODUCTION_READINESS_AUDIT.md` have been resolved while preserving all existing public APIs and functional behavior.

| ID | Priority | Summary of Issue | Commit | Status |
| :--- | :---: | :--- | :---: | :---: |
| **P1-1** | P1 | Non-cancellable `CompletableFuture.get()` in `SingleFlightDeduplicator.execute()` & post-complete `inFlight` race | `27c5b37`, `ccfccca` | **Resolved** |
| **P1-2** | P1 | Synchronous Main-Thread Binder IPC & unbounded memory retention in `AppMetadataCache` / `RecyclerViewAdapter` | `27c5b37`, `ccfccca` | **Resolved** |
| **P1-3** | P1 | Missing cycle/duplicate guard when `followSymlinks = true` in `FullyMulticoreFsScanner` (and `FsScanner` drift) | `27c5b37` | **Resolved** |
| **P2-1** | P2 | Dynamic `BroadcastReceiver` leak in `NotificationUtils.showErrorNotification()` | `5e30c51` | **Resolved** |
| **P2-2** | P2 | `SCAN_ABORTED` UI flicker & stale progress callbacks on rapid scan restart in `ScanService` / `UpdateCallback` | `5e30c51` | **Resolved** |
| **P2-3** | P2 | R8 release keep rules review (`isMinifyEnabled = false`) and legacy `FsScanner` alignment | `27c5b37`, `5e30c51` | **Resolved** |

---

## 2. Implementation Details

### 2.1. Phase 1 — P1 Critical Hardening
1. **`SingleFlightDeduplicator.kt` & `ScanService.kt`**
   - Added `suspend fun executeSuspend(key: K, supplier: suspend () -> V): V` backed by `suspendCancellableCoroutine` on the shared `ConcurrentHashMap<K, CompletableFuture<V>>`.
   - Waiter cancellation cancels only the waiter's derived `completionStage` (`completionStage.cancel(false)`), leaving the owner execution and sibling waiters unaffected.
   - Owner completion/failure removes `(key, newFuture)` from `inFlight` **before** calling `newFuture.complete(...)` / `completeExceptionally(...)`, preventing waking waiters or retries from observing a transient stranded entry.
   - Unwrapped `ExecutionException` / `CompletionException` causes so callers observe root exceptions. Preserved `execute(key, supplier)` for blocking callers.
2. **`AppMetadataCache.kt`, `RecyclerViewAdapter.kt`, & `MainActivity.kt`**
   - Added non-blocking `getCached(packageName)`, asynchronous `loadAsync()` / `loadAsyncWithLoader()`, and `prefetch()` backed by a bounded 2-thread daemon pool (`disky-app-meta-*`) and `inFlight` single-flight deduplication.
   - In `RecyclerViewAdapter.onBindViewHolder()` for `StorageType.APP`, hits bind immediately from memory; misses bind a deterministic placeholder (`name` + `R.drawable.icon_android`) and validate `holder.boundPackageName == name` in `binding.root.post { ... }` to prevent recycled-ViewHolder mismatch.
   - Added `onTrimMemory(level)` (`clear()` on `MODERATE` / `RUNNING_CRITICAL`, `trimToSize(size() / 2)` on `BACKGROUND` / `RUNNING_LOW` / `UI_HIDDEN`) wired from `MainActivity.onTrimMemory()`.
   - Added `registerPackageReceiver()` / `unregisterPackageReceiver()` in `MainActivity` lifecycle for `ACTION_PACKAGE_ADDED`, `ACTION_PACKAGE_REMOVED`, `ACTION_PACKAGE_CHANGED`, and `ACTION_PACKAGE_REPLACED` (`package` scheme), plus `unregisterReceiver()` for `LocalBroadcastManager` in `MainActivity.onDestroy()`.
3. **`FullyMulticoreFsScanner.kt` & `FsScanner.kt`**
   - Added `visitedDirIds: ConcurrentHashMap.newKeySet()` when `config.followSymlinks == true`, keyed by `BasicFileAttributes.fileKey()` (`(st_dev, st_ino)` on POSIX) with fallback to `toRealPath().toString()` and `toAbsolutePath().normalize().toString()`.
   - Recorded `skippedCycles` via `AtomicLong`, prevented infinite recursion and diamond symlink double-counting, and preserved `LinkOption.NOFOLLOW_LINKS` behavior when `followSymlinks == false`.
   - Aligned `FsScanner.kt` with NIO `Files.newDirectoryStream` + `BasicFileAttributes` and identical cycle detection.

### 2.2. Phase 2 — P2 Lifecycle, UI & R8 Review
1. **`ErrorCopyReceiver.kt`, `NotificationUtils.kt`, & `AndroidManifest.xml`**
   - Created manifest-declared `ErrorCopyReceiver` (`android:exported="false"`) and removed `ContextCompat.registerReceiver()` from `NotificationUtils.showErrorNotification()`.
   - Stored `mContext.applicationContext` in `NotificationUtils` and passed bounded stack traces (`take(65_536)`) via `PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE`.
2. **`ScanService.kt` & `UpdateCallback.kt`**
   - Added `UpdateCallback.deactivate()` so superseded or stopped runs immediately stop emitting `NotificationManager` updates and `SCAN_PROGRESSED` broadcasts.
   - Extracted `ScanService.resolveScanOutcome(currentRunId, thisRunId, hasResult)` returning `ScanOutcome.COMPLETED`, `ABORTED`, or `SUPERSEDED`, suppressing `SCAN_ABORTED` broadcasts and `finishService()` when a run was superseded by a newer `serviceRunId`.
3. **`app/proguard-rules.pro` & Release Build Verification**
   - Added explicit ProGuard/R8 keep rules for `BackgroundWorker`, `ErrorCopyReceiver`, `ScanService`, `de.felixnuesse.disky.model.**` (`kotlinx.serialization` models, `Companion.serializer()`, `$$serializer`), and `Glide` modules.
   - Verified `assembleRelease` (including `lintVitalAnalyzeRelease`, `lintVitalRelease`, `packageRelease`) succeeded and produced `disky-release-v2.2.0.apk` (`14M`). Retained `isMinifyEnabled = false` in `app/build.gradle.kts` per policy until a minified release APK can be smoke-tested on a live Android device.

---

## 3. Regression & Stress Coverage

Full Gradle unit test suite executed via `--rerun-tasks` after all code edits (`19/19` tests passed, `0` failures, `0` skipped):

| Test Class | Tests | Scope Covered | Result |
| :--- | :---: | :--- | :---: |
| `ExampleUnitTest` | 1 | Baseline sanity check | **PASS (1/1)** |
| `Phase1ConcurrencyTest` | 3 | Subtree completeness across 10 iterations, `FsScanner` completeness, `stop()` cancellation | **PASS (3/3)** |
| `Phase2OptimizationTest` | 3 | `followSymlinks=false` loop skip, `mergePartialTree()` upward invalidation, batched progress & lazy `Uri` | **PASS (3/3)** |
| `Phase3CacheTest` | 3 | `VolumeSnapshotCache` TTL/LRU/invalidation, `SingleFlightDeduplicator` sharing, `SortingUtils` order | **PASS (3/3)** |
| `Phase1HardeningTest` | 5 | Waiter vs owner coroutine cancellation, `AppMetadataCache` async dedup/trim/invalidation, `followSymlinks=true` cyclic + diamond symlinks | **PASS (5/5)** |
| `Phase2HardeningTest` | 3 | `ScanService.resolveScanOutcome` (`COMPLETED`/`ABORTED`/`SUPERSEDED`), `ErrorCopyReceiver` contract, `ScanConfig` defaults | **PASS (3/3)** |
| `ScannerBenchmarkTest` | 1 | Worker sweep (`1, 2, 4, 8`) + `VolumeSnapshotCache` hit ratio | **PASS (1/1)** |

Standalone `AdversarialAuditHarness` & `FuseValidationHarness` (post-`5e30c51`):
- `FS_EDGE`: `8/8` files, `44/44` dirs, `785/785` bytes, `noDupes=true`, `exactPaths=true`, `errors=0`.
- `FS_SYMLINK_TRUE_HAZARD`: `timedOutInfiniteLoop=false`, `errors=0` (improved from `errors=1` pre-hardening).
- `FS_PERM_DENIED`: `size=512`, `errors=1` (gracefully skipped `chmod 000` directory).
- `FS_MUTATE_DURING_SCAN`: `files=801`, `errors=0`, no `ConcurrentModificationException`.
- `CONC_8_SCANS`: `8/8` passed, `threadsBefore=1, threadsAfter=1`.
- `CONC_CANCEL_20` (15 trials): `avgCancelMs=0.61 ms`, `p95CancelMs=1.31 ms`.
- `CACHE_AUDIT`: `concurrentErrors=0`, `boundedSize=4`, `singleFlightFailedCallers=4`, `inFlightAfterFail=0`, `retryResult=ok_retry`.

---

## 4. Benchmark Comparisons

### 4.1. Synthetic Multi-Workload Benchmarks (Termux ARM64, 3 Warmups + 10 Runs)

| Workload | Workers | Baseline (`7173a80`) Avg / Throughput | Hardened (`5e30c51`) Avg / Throughput | P95 / StdDev (`5e30c51`) | Errors |
| :--- | :---: | :---: | :---: | :---: | :---: |
| `WIDE_SHALLOW_5000` (5,500 files, 11 dirs) | 1 | 86.30 ms / 63,734 files/s | 78.71 ms / 69,875 files/s | 99.13 ms / 16.33 ms | 0 |
| `WIDE_SHALLOW_5000` (5,500 files, 11 dirs) | 2 | 46.91 ms / 117,254 files/s | 26.78 ms / 205,407 files/s | 30.68 ms / 5.45 ms | 0 |
| `WIDE_SHALLOW_5000` (5,500 files, 11 dirs) | 4 | 47.28 ms / 116,321 files/s | 26.29 ms / 209,226 files/s | 29.58 ms / 3.55 ms | 0 |
| `WIDE_SHALLOW_5000` (5,500 files, 11 dirs) | 8 | 46.65 ms / 117,908 files/s | 27.24 ms / 201,873 files/s | 32.83 ms / 4.45 ms | 0 |
| `DEEP_BALANCED_9100` (9,100 files, 364 dirs) | 1 | 323.72 ms / 28,110 files/s | 92.03 ms / 98,885 files/s | 110.07 ms / 11.49 ms | 0 |
| `DEEP_BALANCED_9100` (9,100 files, 364 dirs) | 2 | 71.07 ms / 128,048 files/s | 56.67 ms / 160,565 files/s | 67.52 ms / 9.20 ms | 0 |
| `DEEP_BALANCED_9100` (9,100 files, 364 dirs) | 4 | 84.35 ms / 107,890 files/s | 55.50 ms / 163,957 files/s | 61.05 ms / 5.22 ms | 0 |
| `DEEP_BALANCED_9100` (9,100 files, 364 dirs) | 8 | 129.85 ms / 70,082 files/s | 55.19 ms / 164,892 files/s | 59.30 ms / 5.18 ms | 0 |
| `EMPTY_HEAVY_500_1000` (780 files, 656 dirs) | 1 | 60.40 ms / 12,913 files/s | 29.95 ms / 26,047 files/s | 35.18 ms / 4.76 ms | 0 |
| `EMPTY_HEAVY_500_1000` (780 files, 656 dirs) | 2 | 26.45 ms / 29,491 files/s | **18.32 ms / 42,572 files/s** | 22.88 ms / 3.19 ms | 0 |
| `EMPTY_HEAVY_500_1000` (780 files, 656 dirs) | 4 | 40.09 ms / 19,457 files/s | 21.55 ms / 36,195 files/s | 27.32 ms / 6.18 ms | 0 |
| `EMPTY_HEAVY_500_1000` (780 files, 656 dirs) | 8 | 33.61 ms / 23,204 files/s | 22.63 ms / 34,474 files/s | 27.69 ms / 3.91 ms | 0 |

### 4.2. Real Android 16 (SDK 36) FUSE Traversal Benchmark (`/storage/emulated/0/Pictures`)
- **Corpus:** 1,966 files, 156,264,494 bytes (verified 100% against `Files.walkFileTree` manifest).
- `workers = 1`: `430.48 ms`, `errors = 0`
- `workers = 2`: `229.19 ms`, `errors = 0` (`1.88x` speedup vs 1 worker)
- `workers = 4`: **`199.34 ms`**, `errors = 0` (`2.16x` speedup vs 1 worker; fastest configuration)
- `workers = 8`: `202.32 ms`, `errors = 0` (FUSE contention slightly increases latency past 4 workers)

---

## 5. Android QA Scope & Remaining Limitations

| Validation Item | Executed Here? | Evidence / Limitation |
| :--- | :---: | :--- |
| **FUSE Traversal under `/storage/emulated/0`** | **Yes (Termux Android 16)** | `FuseValidationHarness` scanned `/storage/emulated/0/Pictures` (`1,966` files, `156.26 MB`) with 100% manifest accuracy and `errors=0`. |
| **Debug & Release APK Builds + Android Lint** | **Yes** | `assembleDebug`, `assembleRelease`, `lintVitalAnalyzeRelease`, and `lintVitalRelease` all passed. |
| **`AppScanner` Binder IPC (`StorageStatsManager`)** | **No** | Requires installed APK with `PACKAGE_USAGE_STATS` granted; `adb` is unavailable in this Termux shell. |
| **`ScanService` Foreground Lifecycle & Rapid Restart UI** | **No** | State transitions tested via JVM unit tests (`Phase2HardeningTest`); live foreground service notification & UI require installed APK. |
| **`RecyclerView` Scrolling & `dumpsys gfxinfo`** | **No** | Requires installed APK on a physical/emulator device with `adb shell dumpsys gfxinfo`. |
| **`onTrimMemory()` & `ACTION_PACKAGE_*` Live Broadcasts** | **No** | Core trimming & invalidation logic tested in `Phase1HardeningTest`; system broadcast delivery requires installed APK. |

---

## 6. Final Production Readiness Verdict

**Verdict: `CONDITIONAL PASS`**

All identified P0, P1, and P2 code, concurrency, caching, lifecycle, and build issues have been resolved, verified by full `--rerun-tasks` unit/regression suites (`19/19` passing), adversarial stress tests, and real Android 16 FUSE `/storage/emulated/0` traversal checks. Full unconditional release sign-off requires executing the remaining on-device APK QA checklist (Section 5) via `adb`/Android Studio on an Android device.
