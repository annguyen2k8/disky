# Changelog

All notable changes to this fork of **Disky** (`annguyen2k8/disky`) are documented in this file.

## [2.2.0] — Release Candidate

### Performance & Scanning Engine
- Migrated `FullyMulticoreFsScanner` and `FsScanner` to `java.nio.file.Files.newDirectoryStream` and `BasicFileAttributes` to reduce per-entry `stat()` syscalls.
- Passed `Path` directly across recursive directory tasks instead of recomputing $O(\text{depth})$ `getParentPath()` strings on every directory.
- Deferred `Uri` construction lazily to `RecyclerViewAdapter` binding and removed per-node `System.currentTimeMillis()` allocations from `StoragePrototype`.
- Batched `foundLeaf()` progress callbacks once per directory rather than per file.
- Parallelized `AppScanner` (`StorageStatsManager` Binder IPC) with `FsScanner` (filesystem I/O) on primary storage, replaced `CopyOnWriteArrayList` with `ConcurrentLinkedQueue`, and removed unnecessary `PackageManager.GET_META_DATA` flags.
- Centralized configurable concurrency, cache, and throttling defaults in `ScanConfig`.

### Concurrency, Correctness & Lifecycle Fixes
- Fixed premature `executor.shutdown()` race in `FullyMulticoreFsScanner` and `FsScanner` using `AtomicInteger` active-task tracking and `CountDownLatch` completion barriers so subdirectories are never silently dropped.
- Added cooperative cancellation across `ScanService` (`SupervisorJob` + `cancelAndJoin()`), `Scanner`, `FullyMulticoreFsScanner`, `FsScanner`, and `AppScanner`.
- Added POSIX `fileKey()` (device/inode) with `toRealPath()` fallback cycle and duplicate-traversal detection when `followSymlinks = true`, while preserving `LinkOption.NOFOLLOW_LINKS` when `followSymlinks = false`.
- Made `UpdateCallback` thread-safe using `AtomicLong`/`AtomicInteger` with CAS throttling and added `deactivate()` to prevent stale callbacks.
- Eliminated `SCAN_ABORTED` UI flicker during rapid scan restarts via `ScanService.resolveScanOutcome()`.
- Removed Main-Thread full-tree `result.asJsonString()` serialization from `MainActivity.scanComplete()`.
- Fixed `StoragePrototype.getCalculatedSize(true)` propagation and added upward `invalidateSizeCache()` for `mergePartialTree()`.
- Replaced dynamic `BroadcastReceiver` registration in `NotificationUtils.showErrorNotification()` with static manifest-declared `ErrorCopyReceiver`.

### Caching & UI Improvements
- Added `VolumeSnapshotCache` (thread-safe LRU with configurable TTL and storage-scoped invalidation on manual reload or `DeleteDialog` deletion).
- Added `SingleFlightDeduplicator` with coroutine-cancellable `executeSuspend()` (`suspendCancellableCoroutine`), independent waiter/owner cancellation, and pre-completion `inFlight` cleanup.
- Added asynchronous `AppMetadataCache` with single-flight package loading, `MainActivity.onTrimMemory()` memory eviction, `ACTION_PACKAGE_*` broadcast invalidation, and `RecyclerViewAdapter` placeholder/recycling guards.
- Fixed double-reversal in `SortingUtils` and reused `RecyclerViewAdapter` / `LinearLayoutManager` across folder navigation.

### Release Engineering & Security
- Gated `FileLoggerTree` `DEBUG` logging and `Timber.DebugTree()` behind `BuildConfig.DEBUG` (`Log.WARN` in release).
- Added credential-safe release signing configuration in `app/build.gradle.kts` (environment variables / Gradle properties, no debug fallback, strict missing/partial credential errors, explicit `-PallowUnsignedRelease=true` escape hatch).
- Updated `.gitignore` to exclude keystores and local credential property files.
- Added ProGuard/R8 keep rules in `app/proguard-rules.pro` (`isMinifyEnabled = false` retained pending device QA) and `scripts/verify-release-apk.sh`.
