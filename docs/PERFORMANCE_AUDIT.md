# Disky — Comprehensive Performance & Concurrency Audit

**Repository:** `https://github.com/annguyen2k8/disky` (Fork of `newhinton/disky`, `versionName = "2.2.0"`, `minSdk = 30`, `targetSdk = 36`)  
**Phase:** Deep Performance Audit (READ-ONLY)  
**Scope:** Scanning Performance, Caching Architecture, Multithreading & Concurrency

---

## 1. Executive Summary

Disky is an Android storage analyzer application (Kotlin/JVM, `minSdk = 30`) built around a `ForegroundService` (`ScanService`) that scans the filesystem (`FullyMulticoreFsScanner`), installed application storage (`AppScanner` via `StorageStatsManager`), and system/OS overhead (`SystemScanner`), then publishes the resulting `StorageResult` tree to `MainActivity` through `ResultRepository` (`LiveData`).

A thorough inspection of the actual source code reveals **several critical concurrency bugs (P0)** and **high-impact performance bottlenecks (P1)** that directly affect scan correctness, UI responsiveness, and system resource consumption:

1. **Non-deterministic Subtree Loss (P0):** `FullyMulticoreFsScanner` (and `FsScanner`) invokes `executor.shutdown()` immediately after submitting the `root` folder, while worker threads continue recursively calling `executor.submit(...)` for subdirectories. This triggers `RejectedExecutionException`s that are silently swallowed inside unawaited `Future`s, causing **entire directory subtrees to be silently dropped**.
2. **Data Races & Notification/Broadcast Storm (P0):** `UpdateCallback` mutates `processedSize`, `lastReportedPercentage`, `foundLeafLastAction`, and `currentlyScanningLastAction` across multiple worker threads without synchronization, causing lost progress updates and Binder IPC spam to `NotificationManager` and `LocalBroadcastManager`.
3. **Broken Scan Cancellation (P0):** `ScanService.stopScan()` holds no reference to the active `Scanner`; `Scanner.stop()` fails to set `this.stopped = true`; `AppScanner` performs no cancellation checks. When switching storage volumes or triggering a reload, previous scan tasks continue running in the background and contend with the new scan for I/O and CPU.
4. **Severe Main Thread Blocking (P0/P1):** `MainActivity.scanComplete()` calls `result.asJsonString().toByteArray().size` on the **Main Thread** solely to emit a `Timber.e` debug log, serializing the entire tree of hundreds of thousands of nodes into JSON and allocating massive buffers on the UI thread.
5. **Missing Caching Architecture & Synchronous Main-Thread Binder IPC (P1):**
   - `RecyclerViewAdapter.onBindViewHolder()` synchronously invokes `PackageManager.getApplicationInfo()`, `loadIcon()`, and `isAppEnabled()` (calling `getApplicationInfo()` twice for disabled apps) on the Main Thread during scrolling.
   - `StoragePrototype.getCalculatedSize(true)` does not propagate `forceRecalculation` recursively, producing stale sizes after `mergePartialTree()`.
   - There is no per-volume scan snapshot cache, no negative caching for permission-denied directories, and no single-flight deduplication for concurrent scan requests.
6. **Excessive Allocations & Syscall Overhead (P1):** `FullyMulticoreFsScanner` calls `getParentPath()` ($O(\text{depth})$ recursive string concatenation), `Uri.fromFile().toString()`, and `System.currentTimeMillis()` for **every single file and directory**; it also lacks symlink/bind-mount loop detection, risking infinite recursion or double-counting.

> **Note on Metrics:** In accordance with the READ-ONLY audit constraint, this report does not fabricate or estimate performance improvement percentages. All actual gains must be measured using the benchmarking plan in Section 7 on real devices.

---

## 2. Current Architecture Overview

### 2.1. Entry Points & Module Dependency Graph

```
MainActivity (UI Thread)
  ├── onCreate() / onOptionsItemSelected(reload) / dropdown change / updateWarningElements()
  │     └── refreshData() ──▶ startForegroundService(ScanService)
  ├── LocalBroadcastManager Receiver (SCAN_COMPLETE, SCAN_ABORTED, SCAN_PROGRESSED, SCAN_REFRESH_REQUESTED)
  └── ResultRepository.result.observe(this) ──▶ scanComplete(StorageResult)
        ├── result.asJsonString() [Main Thread!]
        ├── showFolder() / mergePartialTree()
        └── RecyclerViewAdapter (Main Thread) ──▶ Glide (DiskCacheStrategy.ALL) / PackageManager IPC

ScanService (ForegroundService - dataSync)
  └── CoroutineScope(Dispatchers.IO).launch
        ├── UpdateCallback (ScannerCallback) ──▶ NotificationUtils / LocalBroadcastManager
        ├── Scanner.scan(storage, subfolder)
        │     ├── FullyMulticoreFsScanner (Executors.newWorkStealingPool(cores))
        │     ├── AppScanner (Executors.newFixedThreadPool(cores)) [runs sequentially after FsScanner]
        │     └── SystemScanner [computes OS remainder]
        └── ResultRepository.postResult(result)

BackgroundWorker (WorkManager PeriodicWorkRequest)
  └── doWork() ──▶ StorageStatsManager (getTotalSpace / getFreeSpace) ──▶ Low-storage Notification
```

### 2.2. Components & Workload Characteristics

| Component | File Path | Workload Type | Shared / Mutable State |
| :--- | :--- | :--- | :--- |
| `MainActivity` | `app/src/main/java/de/felixnuesse/disky/MainActivity.kt` | UI / Main Thread | `rootElement`, `currentElement`, `lastScanStarted` |
| `ScanService` | `app/src/main/java/de/felixnuesse/disky/background/ScanService.kt` | Service / Coroutine `IO` | `serviceRunId`, `startedScan`, untracked `CoroutineScope` |
| `Scanner` | `app/src/main/java/de/felixnuesse/disky/scanner/Scanner.kt` | Orchestrator | `fsScanner`, `stopped`, `lastTimestamp` |
| `FullyMulticoreFsScanner` | `app/src/main/java/de/felixnuesse/disky/scanner/FullyMulticoreFsScanner.kt` | **I/O-bound** (`getdents`/`stat` syscalls over FUSE/F2FS) | `stopped`, `executor` (`WorkStealingPool`), `StoragePrototype.children` |
| `FsScanner` | `app/src/main/java/de/felixnuesse/disky/scanner/FsScanner.kt` | **I/O-bound** (Legacy, currently commented out at `Scanner.kt:46`) | Same as `FullyMulticoreFsScanner` |
| `AppScanner` | `app/src/main/java/de/felixnuesse/disky/scanner/AppScanner.kt` | **IPC-bound** (Binder IPC to `StorageStatsService`) | `stack` (`ConcurrentLinkedDeque`), `results` (`CopyOnWriteArrayList`) |
| `SystemScanner` | `app/src/main/java/de/felixnuesse/disky/scanner/SystemScanner.kt` | Lightweight CPU-bound (subtraction) | Mutates `root.addChildren(sys)` |
| `UpdateCallback` | `app/src/main/java/de/felixnuesse/disky/background/UpdateCallback.kt` | IPC / Broadcast | `processedSize`, `lastReportedPercentage`, timestamps (unsafe) |
| `ResultRepository` | `app/src/main/java/de/felixnuesse/disky/scanner/ResultRepository.kt` | Singleton State | `_result` (`MutableLiveData<StorageResult>`) |
| `StoragePrototype` | `app/src/main/java/de/felixnuesse/disky/model/StoragePrototype.kt` | In-memory Tree Model | `children: ArrayList`, `parent`, `calculatedSize`, `percent` |
| `RecyclerViewAdapter` | `app/src/main/java/de/felixnuesse/disky/ui/RecyclerViewAdapter.kt` | UI Binding / Glide / PM IPC | Reads `folders`, invokes `PackageManager` synchronously |

---

## 3. Scanning Pipeline Analysis

Execution flow when a scan is triggered (`MainActivity.refreshData()` → `ScanService.onStartCommand()`):

1. **Initialization & Dispatch (`MainActivity.kt:382-393` → `ScanService.kt:41-75`):**
   - `MainActivity` hides the list, shows the Lottie loading animation, and starts `ScanService` via `startForegroundService(service)`.
   - `ScanService` calls `startForeground(...)`, invokes `stopScan()` if `serviceRunId != 0L` (which fails to stop the previous `Scanner`), and launches a new `CoroutineScope(Dispatchers.IO)` coroutine.
2. **Preparation (`Scanner.kt:36-51`):**
   - Resolves the target `StorageVolume` by name or UUID (`findStorageByNameOrUUID`).
   - Calls `callback?.setMaxSize(getTotalSpace(...))`.
   - Instantiates `FullyMulticoreFsScanner(callback)` (creating a fresh `ForkJoinPool` sized to `Runtime.getRuntime().availableProcessors()` per scan).
3. **Filesystem Scan (`FullyMulticoreFsScanner.kt:32-85`):**
   - Creates `StorageBranch(rootFolder)` and executes `submit(root)` → `executor.shutdown()` → `executor.awaitTermination(...)`.
   - Inside `scanFolder(folder)`:
     - Calls `folder.getParentPath()` (traverses parent pointers up to `root` to concatenate the path string).
     - Calls `callback?.currentlyScanning(directory.absolutePath)`.
     - Calls `directory.listFiles()` and iterates sequentially over each entry:
       - If `it.isFile`: instantiates `StorageLeaf(name, FILE, it.length())`, computes `Uri.fromFile(it).toString()`, sets `parent`, appends to `folder.children`, and calls `callback?.foundLeaf(size)`.
       - If `it.isDirectory`: instantiates `StorageBranch(name, FOLDER)`, sets `parent`, appends to `folder.children`, and calls `submit(storageElementEntry)`.
4. **Application Scan (`Scanner.kt:59-73` → `AppScanner.kt:37-113`) — Sequential after FS scan:**
   - Runs only when `selectedStorage.isPrimary` and (`subfolder` is blank or matches the Apps folder name).
   - Creates `Executors.newFixedThreadPool(cores)`.
   - Calls `packageManager.getInstalledApplications(PackageManager.GET_META_DATA)`.
   - Pushes all packages into `ConcurrentLinkedDeque`, submits `cores` worker loops polling from the deque and calling `storageStatManager.queryStatsForPackage(...)`.
   - Appends non-empty app entries to `CopyOnWriteArrayList` `results`, copies them into `appfolder`, and attaches `appfolder` to `rootElement`.
5. **System Space Calculation (`Scanner.kt:74-85` → `SystemScanner.kt:11-16`) — Sequential after `AppScanner`:**
   - Computes `sys.size = totalSpace - freeSpace - root.getCalculatedSize()`.
6. **Result Aggregation & Delivery (`Scanner.kt:88-97` → `ScanService.kt:86-88` → `MainActivity.kt:150-256`):**
   - `Scanner` calls `rootElement?.getCalculatedSize(true)` to roll up tree sizes.
   - `ScanService` posts `StorageResult` via `ResultRepository.postResult(result)` and broadcasts `SCAN_COMPLETE`.
   - `MainActivity.scanComplete()` receives the result on the **Main Thread**, calls `result.asJsonString()` to log its serialized byte size, then runs `showFolder()` (or `mergePartialTree()`), `SortingUtils.getSortedList()`, and constructs a new `RecyclerViewAdapter`.

---

## 4. Identified Performance Bottlenecks

### [P0-1] Premature `executor.shutdown()` Causing `RejectedExecutionException` and Dropped Subtrees
- **File & Class/Function:** `app/src/main/java/de/felixnuesse/disky/scanner/FullyMulticoreFsScanner.kt` (`internalFullyMultithreadedScan`, `submit`, `scanFolder`, lines 23–30, 52–60, 77–82); same pattern in `FsScanner.kt` (lines 23–29, 51–59, 76–81).
- **Root Cause:** `internalFullyMultithreadedScan()` calls `submit(root)` and immediately invokes `executor.shutdown()` followed by `executor.awaitTermination(...)`. Once `shutdown()` is called on an `ExecutorService`, its state transitions to `SHUTDOWN`, causing any subsequent recursive `executor.submit(...)` calls from worker threads (for subdirectories) to throw `RejectedExecutionException`. Because the `Future` returned by `executor.submit` is never `.get()`-ed, the exception is silently swallowed.
- **Actual Impact:** Any subdirectory discovered after `shutdown()` is silently dropped. Scan results are incomplete, reported `used` space is underestimated, and `SystemScanner` attributes the missing file space to `OS` (inflating reported system usage).
- **Priority:** **P0 (Critical)**
- **Resolution:** Replace `submit` + immediate `shutdown()` with active-task tracking (`AtomicInteger activeTasks` + `CompletableFuture`/`CountDownLatch`), a `ForkJoinPool` with `RecursiveAction`/`CountedCompleter`, or Kotlin Coroutines (`coroutineScope` with a bounded worker pool/`Channel`). Only shut down or complete after `activeTasks.decrementAndGet() == 0`.
- **Verification:** Write a unit/instrumentation test on a synthetic multi-level directory tree (e.g., depth 8, 5,000 directories, 20,000 files), run 50 iterations, and assert that total file count and byte sum match a single-threaded reference traversal with zero `RejectedExecutionException`s.

---

### [P0-2] Data Races in `UpdateCallback` and Notification/Broadcast Storm
- **File & Class/Function:** `app/src/main/java/de/felixnuesse/disky/background/UpdateCallback.kt` (`currentlyScanning`, `foundLeaf`, lines 13–62).
- **Root Cause:** `processedSize`, `lastReportedPercentage`, `foundLeafLastAction`, and `currentlyScanningLastAction` are unsynchronized primitives mutated concurrently by all `cores` worker threads in `FullyMulticoreFsScanner` and `AppScanner`. `processedSize += size` suffers lost updates, and the `< 100ms` throttle check is a check-then-act race allowing multiple threads to pass simultaneously.
- **Actual Impact:** Inaccurate progress percentages; multiple threads concurrently issuing `notificationUtils.updateOngoing()` (Binder IPC to `NotificationManagerService`) and `LocalBroadcastManager.sendBroadcast()`, causing IPC contention, UI frame drops, and Android notification rate-limiting.
- **Priority:** **P0 (Critical)**
- **Resolution:** Use `AtomicLong` for `processedSize` and `lastUpdateTimeMs` (using `compareAndSet` so at most one thread emits an update per 150–250ms window) and `AtomicInteger` for `lastReportedPercentage`. Additionally, accumulate file sizes locally per directory in `scanFolder` and flush once per directory rather than invoking `foundLeaf()` per file.
- **Verification:** Multi-threaded stress test invoking `foundLeaf(1)` 100,000 times across 8 threads; assert `processedSize == 100_000` and `NotificationManager.notify()` call count does not exceed `duration_ms / throttle_interval`.

---

### [P0-3] Broken Cancellation (`ScanService.stopScan()` & `Scanner.stop()`)
- **File & Class/Function:** `background/ScanService.kt` (`onStartCommand`, `stopScan`, lines 56–60, 75, 102–110); `scanner/Scanner.kt` (`stop`, `scan`, lines 23, 32–34, 54, 69, 81); `scanner/FullyMulticoreFsScanner.kt` (`stopped`, lines 19, 40–42); `scanner/AppScanner.kt`.
- **Root Cause:**
  1. `ScanService` does not retain a reference to the active `Scanner` or `Job`; `stopScan()` merely resets `serviceRunId = 0`.
  2. `Scanner.stop()` calls `fsScanner?.stop()` but never sets `this.stopped = true`, leaving `if (stopped)` checks in `Scanner.scan()` as dead code.
  3. `FullyMulticoreFsScanner.stopped` is not `@Volatile`, and `stop()` does not call `executor.shutdownNow()`.
  4. `AppScanner` has no cancellation flag or check.
- **Actual Impact:** Switching volumes or tapping Reload repeatedly spawns overlapping background scans that contend for flash I/O and Binder IPC, increasing scan latency and battery drain.
- **Priority:** **P0 (Critical)**
- **Resolution:** Track `activeJob: Job?` and `activeScanner: Scanner?` in `ScanService`. On a new `onStartCommand` or `onDestroy()`, invoke `activeScanner?.stop()` and `activeJob?.cancel()`. Mark `stopped` as `@Volatile` in `Scanner`, `FsScanner`, and `AppScanner`; call `executor.shutdownNow()` on stop; check `isActive` / `stopped` in `AppScanner` and `FsScanner` loops.
- **Verification:** Trigger 5 consecutive reloads within 500ms; verify via profiler/logs that only one `Scanner` remains active and old pools terminate in < 100ms.

---

### [P0-4] Full `StorageResult` JSON Serialization on the Main Thread for Debug Logging
- **File & Class/Function:** `app/src/main/java/de/felixnuesse/disky/MainActivity.kt` (`scanComplete`, lines 216–219).
- **Root Cause:** `result.asJsonString().toByteArray().size` is executed directly on the UI Thread inside `scanComplete()` solely to format the JSON byte size for `Timber.tag("POST_SCAN").e(...)`.
- **Actual Impact:** On large filesystems (100k–500k nodes), `kotlinx.serialization.json.Json.encodeToString` allocates tens of megabytes of `String` and `ByteArray` objects on the Main Thread, causing GC pauses and UI freezes (ANR risk).
- **Priority:** **P0 (Critical)**
- **Resolution:** Remove `result.asJsonString()` from `scanComplete()`. If tree size telemetry is needed for debugging, track `branchCount` and `leafCount` during scanning or compute diagnostics on a background thread in debug builds only.
- **Verification:** Measure `scanComplete()` Main Thread execution time using Android Studio CPU Profiler / System Trace before and after removal on a 100k-node tree.

---

### [P1-1] Syscall Overhead, $O(\text{depth})$ `getParentPath()`, and Per-File `Uri`/`Timestamp` Allocations
- **File & Class/Function:** `scanner/FullyMulticoreFsScanner.kt` (`scanFolder`, lines 62–83); `model/StoragePrototype.kt` (`scanDate` line 11, `getParentPath` lines 33–44).
- **Root Cause:**
  - `File(folder.getParentPath())` walks up to `root` concatenating path strings for every directory.
  - `directory.listFiles()` allocates a `File` array and performs separate `isFile`, `isDirectory`, and `length()` calls (each potentially triggering extra `stat()` syscalls through Android's FUSE layer).
  - `Uri.fromFile(it).toString()` allocates a `Uri` and `String` for **every file** on disk, even though `uri` is only read when the user scrolls to that specific file in the UI.
  - `var scanDate = System.currentTimeMillis()` executes in the constructor of **every** `StorageLeaf` and `StorageBranch`.
  - No symlink check (`Files.isSymbolicLink(path)`): following directory symlinks risks infinite recursion or double-counting.
- **Actual Impact:** High GC pressure from millions of short-lived allocations, elevated FUSE IPC latency on Android 11+, and hang/duplication risk on cyclic symlinks.
- **Priority:** **P1 (High impact)**
- **Resolution:**
  - Pass `dirFile: File` (or `java.nio.file.Path`) directly in scan tasks instead of calling `getParentPath()`.
  - Use `java.nio.file.Files.newDirectoryStream` / `BasicFileAttributes` (available since API 26, `minSdk = 30`) or `Os.lstat` to retrieve file type, size, and symlink status with fewer syscalls.
  - Remove `uri` from the scan hot path and construct `Uri.fromFile(File(leaf.getParentPath()))` **lazily** in `RecyclerViewAdapter` on bind.
  - Remove per-node `scanDate`, keeping a single scan timestamp on `StorageResult`.
- **Verification:** Compare Heap Allocation rate (MB/s), GC pause count, and Total Scan Time in Android Memory & CPU Profiler on a 50,000-file test corpus.

---

### [P1-2] Non-Recursive `getCalculatedSize(true)` Invalidation & Redundant Main-Thread Traversal
- **File & Class/Function:** `model/StoragePrototype.kt` (`getCalculatedSize`, lines 22–31); `MainActivity.kt` (`scanComplete` line 249, `updateStaticElements` line 423); `Scanner.kt` (line 93).
- **Root Cause:**
  - `getCalculatedSize(forceRecalculation: Boolean)` calls `it.getCalculatedSize()` (defaulting to `false`) on children. When `mergePartialTree()` replaces a deep subtree and calls `rootElement?.getCalculatedSize(true)`, intermediate ancestor nodes retain stale `calculatedSize != null` values and return outdated sizes.
  - `MainActivity.updateStaticElements()` (line 423) calls `currentRoot.getCalculatedSize(true)` again on the Main Thread right after `Scanner.kt:93` already computed it.
- **Actual Impact:** Stale size totals after partial scans plus a redundant full-tree traversal on the UI Thread.
- **Priority:** **P1 (High impact)**
- **Resolution:** In `mergePartialTree()`, invalidate `calculatedSize = null` upward along the `parent` chain to `root` ($O(\text{depth})$ instead of $O(N)$ full-tree recomputation). In `updateStaticElements()`, call `currentRoot.getCalculatedSize(false)`.
- **Verification:** Unit test `mergePartialTree()` on a 3-level tree and assert `root.getCalculatedSize()` reflects the updated subtree size without forcing recalculation of untouched branches.

---

### [P1-3] `AppScanner` Uses `CopyOnWriteArrayList`, Unneeded `GET_META_DATA`, and Runs Sequentially
- **File & Class/Function:** `scanner/AppScanner.kt` (lines 30, 34, 45, 110); `scanner/Scanner.kt` (lines 53–73).
- **Root Cause:**
  - `results = CopyOnWriteArrayList()` copies the entire backing array on every `results.add(app)` ($O(N^2)$).
  - `getInstalledApplications(PackageManager.GET_META_DATA)` deserializes `metaData` `Bundle`s for all packages even though `AppScanner` only reads `packageInfo.packageName`.
  - `AppScanner` waits for `FullyMulticoreFsScanner` to finish before starting, even though filesystem I/O and `StorageStatsManager` Binder IPC are independent.
- **Actual Impact:** Unnecessary sequential wait time and quadratic array allocations on devices with 200–500+ installed apps.
- **Priority:** **P1 (High impact)**
- **Resolution:** Replace `CopyOnWriteArrayList` with `ConcurrentLinkedQueue` (or per-worker local lists merged once). Pass flag `0` (or `PackageManager.ApplicationInfoFlags.of(0)` on API 33+). Run `AppScanner` concurrently with `FsScanner` on primary storage.
- **Verification:** Measure `AppScanner` duration and total `Scanner.scan()` wall-clock time (overlapped vs sequential) on a device with >150 installed apps.

---

### [P1-4] Synchronous Binder IPC on the Main Thread in `RecyclerViewAdapter` & Missing App Metadata Cache
- **File & Class/Function:** `ui/RecyclerViewAdapter.kt` (`onBindViewHolder`, lines 83–93); `extensions/packageinfo.kt` (`getAppname`, `getAppIcon`, `getAppIconDisabled`, `isAppEnabled`, lines 14–43, 57–61).
- **Root Cause:** For each `StorageType.APP` row, `onBindViewHolder` synchronously calls `getAppname()`, `getAppIcon()`, and `isAppEnabled()`—and for disabled apps calls `getAppname()` and `getAppIconDisabled()` (which calls `getAppIcon()` a second time). Each call performs a `packageManager.getApplicationInfo(packageName, 0)` Binder IPC and decodes icons on the Main Thread during scroll.
- **Actual Impact:** Frame drops / jank (> 16ms/frame) when opening or scrolling the Apps list.
- **Priority:** **P1 (High impact)**
- **Resolution:** Introduce an in-memory `AppMetadataCache` (`LruCache` / bounded `ConcurrentHashMap`) populated asynchronously (or lazily on `Dispatchers.IO` with placeholder drawables), fetching `ApplicationInfo` once per package to extract label, icon, and `enabled` state together.
- **Verification:** Measure P95/P99 frame times via `adb shell dumpsys gfxinfo` while flinging the Apps `RecyclerView`.

---

### [P2-1] `MainActivity.showFolder()` Recreates `RecyclerViewAdapter` & `SortingUtils` Double-Reverses
- **File & Class/Function:** `MainActivity.kt` (`showFolder`, lines 505–532); `ui/utils/SortingUtils.kt` (`getSortedList`, lines 12–26).
- **Root Cause:** `SortingUtils.getSortedList()` reads `SharedPreferences` on every folder navigation; the name-sorting branch calls `.reversed()` twice (lines 22 and 25), allocating extra lists. `showFolder()` instantiates a new `LinearLayoutManager` and `RecyclerViewAdapter` on every click instead of updating an existing adapter.
- **Actual Impact:** Minor UI thread latency and extra allocations when navigating directories containing thousands of direct children.
- **Priority:** **P2 (Medium impact)**
- **Resolution:** Fix `SortingUtils` to avoid double `.reversed()` (use `compareByDescending` or sort once) and pass the sort order in. Reuse `LinearLayoutManager` and update items via `ListAdapter` / `DiffUtil` (offloading diffing to a background thread for large lists).
- **Verification:** Benchmark `showFolder()` execution time on a directory with 5,000 direct children.

---

### [P2-2] Continuous `Log.DEBUG` File Logging to External Storage
- **File & Class/Function:** `LoggingUtils.kt` (`configure`, lines 13–29); unconditional `Timber.e` calls in `MainActivity.kt` (`showFolder` lines 445–503), `Scanner.kt`, and `ScanService.kt`.
- **Root Cause:** `FileLoggerTree` persists all logs at `Log.DEBUG` and above into rotating files (`disky-log-%g.txt`, up to 20 × 5MB = 100MB), while UI and scan paths emit frequent unconditional `Timber.e` logs.
- **Actual Impact:** Unnecessary disk write I/O during normal usage and release builds.
- **Priority:** **P2 (Medium impact)**
- **Resolution:** Gate `Timber.DebugTree()` and verbose `FileLoggerTree` levels behind `BuildConfig.DEBUG` or an explicit user diagnostic toggle; restrict release file logging to `WARN`/`ERROR`.
- **Verification:** Measure disk write syscalls and log file growth during a full scan in a release build.

---

### [P3-1] `isMinifyEnabled = false` in Release Build
- **File & Class/Function:** `app/build.gradle.kts` (lines 29–35).
- **Root Cause:** Release builds disable R8/ProGuard (`isMinifyEnabled = false`), skipping bytecode shrinking, optimization, and inlining.
- **Actual Impact:** Larger APK size and slightly slower cold-start and runtime execution.
- **Priority:** **P3 (Optional optimization)**
- **Resolution:** Evaluate enabling `isMinifyEnabled = true` with keep rules for `kotlinx.serialization` and `Glide`.
- **Verification:** Compare release APK size and cold-start time via `adb shell am start -W`.

---

## 5. Caching Architecture Assessment

### 5.1. Current Caching State
- `StoragePrototype.calculatedSize`: Per-node memoization with an **invalidation bug** during `mergePartialTree()` (does not propagate recalculation or invalidate ancestors).
- `Glide` (`DiskCacheStrategy.ALL` at `RecyclerViewAdapter.kt:147`): Effectively caches image/video file thumbnails.
- `ResultRepository`: Retains only the latest `StorageResult` in a `MutableLiveData`; lost on process death or when switching between `StorageVolume`s.

### 5.2. Proposed Cache Strategies

| Cache Layer | Mechanism | Stored Data | TTL / Invalidation | Rationale & Benefit |
| :--- | :--- | :--- | :--- | :--- |
| **In-memory App Metadata Cache** | `android.util.LruCache` (or bounded `ConcurrentHashMap`) | `packageName -> AppMeta(label, icon, enabled, lastUpdateTime)` | Invalidate when `lastUpdateTime` changes or on `PACKAGE_CHANGED`/`REMOVED` broadcast | Eliminates repeated Main-Thread Binder IPC during `RecyclerView` scrolling. |
| **Per-Volume Scan Snapshot Cache** | In-memory LRU (2–3 volumes) + Async Disk Snapshot (compact binary/JSON on `Dispatchers.IO`) | `StorageResult` tree keyed by `volumeUuid` | **Stale-while-revalidate:** Short TTL (e.g., 5–10 min); display cached tree immediately while refreshing in background; invalidate affected branch on `DeleteDialog` deletion | Enables instant switching between Internal Storage / SD Card and fast app relaunch. |
| **Request Deduplication (Single-Flight)** | `Mutex` + `Map<ScanKey, Deferred<StorageResult>>` in `ScanCoordinator` | `ScanKey(volumeUuid, subpath)` | Cleared upon scan completion or cancellation | Prevents duplicate concurrent scans triggered by `onCreate()`, `updateWarningElements()`, and rapid reload taps. |
| **Negative Caching (Per-Scan Session)** | `ConcurrentHashMap.newKeySet<String>()` scoped to one scan | Paths returning `null`/`EACCES` or already-visited symlink/inode targets | Scoped to a single scan execution | Avoids retrying unreadable directories and prevents symlink/bind-mount loops. |

### 5.3. Data Cacheability Classification
- **Safe to cache (medium/long):** App icons and labels (keyed by `packageName + lastUpdateTime`), static `StorageVolume` metadata.
- **Short TTL / Requires revalidation:** Volume capacity (`StorageStatsManager.getTotalBytes`/`getFreeBytes`), directory tree snapshots (external apps mutate the filesystem continuously).
- **Do NOT cache:**
  - Individual `StorageLeaf` objects in an external LRU cache: cache key/entry overhead exceeds the memory footprint of `StorageLeaf` itself.
  - Recursive directory skipping based solely on `dir.lastModified()`: on Linux/Android (F2FS/ext4/FUSE), a parent directory's `mtime` does **not** update when files in nested subdirectories change, which would silently serve stale data.

---

## 6. Multithreading & Concurrency Assessment

### 6.1. Workload-Driven Concurrency Strategy
- **Filesystem Traversal (`FullyMulticoreFsScanner`):** **I/O-bound** (`getdents64` + `lstat`/`statx` syscalls routed through Android's FUSE daemon `MediaProvider` on `/storage/emulated/0`).
  - Spawning `Runtime.getRuntime().availableProcessors()` threads (typically 8 on mobile SoCs) is not always optimal: excessive concurrency increases contention on the FUSE daemon and kernel VFS locks, whereas 1 thread underutilizes flash I/O queue depth.
  - **Recommendation:** Use a configurable, bounded worker pool (suggested default `min(cores, 4..6)` for internal storage) decoupled from raw CPU core count.
- **App Stats Scanning (`AppScanner`):** **Binder IPC-bound** (waiting on `system_server` / `installd`). Can run concurrently on a small bounded pool (2–4 workers) **in parallel** with `FsScanner` instead of sequentially after it.
- **Kotlin Coroutines vs Java `Executors`:** The project already depends on `kotlinx.coroutines` (`ScanService.kt:14-16`). Standardizing on Coroutines (`Dispatchers.IO.limitedParallelism(N)`, `supervisorScope`, `Channel`, and structured `Job` cancellation) or a single lifecycle-managed `ForkJoinPool` will:
  1. Eliminate per-scan `ExecutorService` creation and thread leaks.
  2. Provide clean **cooperative cancellation** from `ScanService` down to every worker.

### 6.2. Concurrency Hardening Checklist
1. **Task Completion Tracking (Replacing premature `shutdown()`):** Use `ForkJoinTask`/`CountedCompleter` or `AtomicInteger pendingTasks` + `CompletableDeferred<Unit>` (completing only when `pendingTasks.decrementAndGet() == 0`).
2. **Thread-Safe Tree Aggregation:** Ensure each `StorageBranch` is owned and populated by **at most one worker** during `scanFolder`, and only publish the completed tree across a synchronization barrier (`await()`/`join()`).
3. **Bounded Queues & Backpressure:** Replace unbounded work-stealing submission with a bounded `Channel` or depth-first `ForkJoinTask` execution to cap queue memory on wide/deep directory trees.
4. **Timeout, Retry & Error Isolation:** Catch `SecurityException`, `IOException`, and `NameNotFoundException` at the individual directory/package level so a single inaccessible entry does not abort the entire scan, while tracking `errorCount` for observability.

---

## 7. Benchmarking Strategy

Because this phase is **READ-ONLY**, no simulated performance numbers are reported. The following benchmark plan establishes how to measure actual bottlenecks and validate optimizations on real Android hardware:

### 7.1. Target Metrics

| Metric | Purpose | Measurement Method on Android / Disky |
| :--- | :--- | :--- |
| **Total scan time** | End-to-end wall-clock duration from `ScanService` start to `MainActivity.scanComplete()` render | `SystemClock.elapsedRealtimeNanos()` at `ScanService` & `MainActivity` |
| **Throughput** | Objects (files + dirs + apps) processed per second | `(totalFiles + totalDirs + totalApps) / totalScanTimeSec` |
| **Average latency** | Mean time per directory / per app | Total stage time / directory count (or app count) |
| **P95 / P99 latency** | Tail latency of `scanFolder()`, `queryStatsForPackage()`, and UI frame rendering | Latency histogram / `adb shell dumpsys gfxinfo <pkg> framestats` |
| **Cache hit ratio** | Effectiveness of `AppMetadataCache` and `VolumeSnapshotCache` | `hits / (hits + misses)` |
| **CPU utilization** | Process and kernel/FUSE CPU usage | Android Studio CPU Profiler / Perfetto (`sched_switch`, CPU frequency) |
| **Memory usage** | Peak Java Heap, Native Heap, GC pause count & duration | Android Studio Memory Profiler / `Debug.MemoryInfo` |
| **Thread utilization** | Worker active vs blocked/idle time | Perfetto thread state trace (Running vs Sleeping vs Blocked) |
| **Request count** | `stat`/`listFiles` syscall count and `PackageManager`/`StorageStatsManager` Binder calls | Instrumentation counters in `FsScanner` / `AppScanner` |
| **Error rate** | Ratio of failed/dropped directories or apps | `failedDirs / totalDirs`, `failedApps / totalApps` |

### 7.2. Benchmark Scenarios
1. **Baseline:** Current code (no snapshot/app cache, `FullyMulticoreFsScanner` + sequential `AppScanner`).
2. **Cache Enabled:** `AppMetadataCache` + `VolumeSnapshotCache` enabled (cold vs warm runs).
3. **Concurrent Scanning (Fixed + Pipelined):** Fixed `shutdown()` bug, overlapped `FsScanner` + `AppScanner`, `Path`/lazy `Uri`.
4. **Cache + Concurrent Scanning:** Combined optimizations.
5. **Different Worker Counts:** Sweep `N ∈ {1, 2, 4, 6, 8, cores}` for `FsScanner` on both Internal Storage (FUSE) and removable SD Card.
6. **Different Cache Configurations:** Vary `AppMetadataCache` capacity (50, 200, 500 entries) and `VolumeSnapshotCache` TTL.
7. **Large Workload & Repeated Workload:**
   - *Large:* Test corpus with ≥ 100,000 files, depth ≥ 10, ≥ 200 installed apps.
   - *Repeated:* 5 consecutive scans, rapid folder navigation, and reload after single-file deletion.

### 7.3. Profiling Tooling
- **Android Studio Profiler / Perfetto:** Inspect I/O wait, FUSE daemon contention, GC pauses, and Main Thread stalls.
- **Jetpack Macrobenchmark:** Measure cold startup and `FrameTimingMetric` while scrolling `RecyclerView`.
- **Simpleperf:** Native/ART callstack sampling to isolate time spent in syscalls (`lstat`/`getdents`), `kotlinx.serialization`, and `PackageManager` IPC.

---

## 8. Optimization Opportunities

Evaluation of optimization techniques by practical fit for Disky:

| Technique | Fit for Disky | Assessment |
| :--- | :--- | :--- |
| **Concurrent Scanning (Overlap FS + App)** | **High Fit** | `FsScanner` (disk I/O) and `AppScanner` (Binder IPC) are independent; overlapping them reduces total wall-clock time with minimal complexity. |
| **Lazy Evaluation (`Uri`, `getParentPath`)** | **High Fit** | 99.9% of scanned files are never opened by the user; deferring `Uri` construction until `RecyclerViewAdapter` bind saves significant heap memory. |
| **Batched Progress Updates** | **High Fit** | Accumulating leaf sizes per directory in `scanFolder()` and updating `AtomicLong` once per directory cuts contention and `currentTimeMillis()` calls. |
| **Bounded Queues & Backpressure** | **Good Fit** | Necessary with Coroutine `Channel` or `ThreadPoolExecutor` to prevent OOM on extremely wide/deep directory trees. |
| **In-Memory App Metadata Cache** | **High Fit** | Low memory overhead (`LruCache`), eliminates scroll jank in the Apps list. |
| **Incremental Scanning (via `mtime`)** | **Poor Fit (Avoid for deep trees)** | Parent `mtime` on Android does not reflect nested subdirectory mutations; tracking global `FileObserver`/`MediaStore` events adds high complexity and risks silent staleness. Prefer existing *Partial Scan* (for deletions/folder reloads) with fixed `mergePartialTree()`. |
| **Custom Work-Stealing Implementation** | **Unnecessary (Over-engineering)** | Standard JVM `ForkJoinPool` or `Dispatchers.IO.limitedParallelism(N)` already handles tree traversal efficiently on mobile. |
| **Dynamic Adaptive Concurrency** | **Premature (Over-engineering)** | Static, configurable per-storage limits (e.g., `min(cores, 4)` for Internal/FUSE, `2` for slower SD Cards) are simpler and easier to tune. |

---

## 9. Risks & Compatibility

| Risk | Potential Cause During Optimization | Mitigation |
| :--- | :--- | :--- |
| **Missing or duplicate scan results** | Buggy `activeTasks` completion counter; following directory symlinks or bind-mounts (`/sdcard` vs `/storage/emulated/0`) | Check `Files.isSymbolicLink()`, deduplicate visited directories by `(st_dev, st_ino)` or canonical path, and verify totals against a single-threaded reference test. |
| **Stale cache data** | Serving cached snapshots after external apps or the user modify files | Use *Stale-While-Revalidate* with visible scan age, and invalidate affected subtrees when `DeleteDialog` deletes a file/folder. |
| **Race conditions / Deadlocks** | Concurrent writes to `StoragePrototype.children` or `UpdateCallback` | Enforce single-writer ownership per `StorageBranch` during scan; use lock-free `Atomic*` for progress; avoid nested locks. |
| **Memory leaks & Resource exhaustion** | `ScanService` leaking Activity `Context` or failing to shut down pools on `stop()` | Use `applicationContext` in `UpdateCallback` and caches; cancel `Job` and `shutdownNow()` pools in `ScanService.onDestroy()`. |
| **Request flooding / Unhandled worker exceptions** | Unbounded `StorageStatsManager` calls or a single `SecurityException`/`IOException` crashing the pool | Bound `AppScanner` concurrency (2–4 workers); wrap per-node operations in `try/catch` (`SecurityException`, `IOException`, `NameNotFoundException`). |
| **Breaking Public API / Behavior** | Changing signatures of `ScannerInterface`, `ScannerCallback`, `ResultRepository`, or `StorageResult` | Preserve all existing public contracts (`Scanner.scan()`, `Scanner.stop()`, `ResultRepository.result`, `StorageResult`); keep optimizations internal and backward-compatible. |

---

## 10. Target Architecture & Prioritized Implementation Roadmap

### 10.1. Proposed Target Architecture

```
┌─────────────────────────────────────────────────────────────────────────┐
│                             MainActivity (UI)                           │
│  - AppMetadataCache (LruCache: label, icon, enabled)                    │
│  - DiffUtil / ListAdapter (reuses Adapter & LayoutManager)              │
│  - Zero JSON serialization on Main Thread                               │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ Intent (START / STOP) / LiveData
                                ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                    ScanService (Managed Lifecycle)                      │
│  - SupervisorJob + activeScanJob (cancels prior scan before starting)   │
│  - Single-Flight Deduplicator (Mutex + Map<ScanKey, Deferred>)          │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │
                                ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                      ScanOrchestrator (Scanner)                         │
│  ┌──────────────────────────────┐  ┌─────────────────────────────────┐  │
│  │ FsScanEngine (Coroutine/FJP) │  │ AppScanEngine (Bounded IPC Pool)│  │
│  │ - Bounded workers (N_fs)     │  │ - Bounded workers (N_app)       │  │
│  │ - Symlink/loop guard         │  │ - ConcurrentLinkedQueue         │  │
│  │ - Lazy Uri & direct Path     │  │ - No GET_META_DATA overhead     │  │
│  │ - Batched progress updates   │  │ - Cooperative cancellation      │  │
│  └──────────────┬───────────────┘  └────────────────┬────────────────┘  │
│                 └─────────────────┬─────────────────┘                   │
│                                   ▼                                     │
│                    ResultAggregator & SystemScanner                     │
│                    - Thread-safe size rollup                            │
│                    - Error counter & partial-failure tolerance          │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │
                                ▼
┌─────────────────────────────────────────────────────────────────────────┐
│                         Cache & Progress Layer                          │
│  - VolumeSnapshotCache (In-memory LRU + Async Disk Persistence + TTL)   │
│  - AtomicProgressReporter (AtomicLong + CAS throttle 150-250ms)         │
└─────────────────────────────────────────────────────────────────────────┘
```

#### Configurable Parameters (`ScanConfig`, avoiding hard-coded constants)
- `fsConcurrency`: `min(availableProcessors, 4)` (tunable per storage type: Internal vs Removable).
- `appConcurrency`: `min(availableProcessors, 4)` (capped at 4 for Binder IPC).
- `progressThrottleMs`: `200L` ms.
- `snapshotCacheTtlMs`: `300_000L` ms (5 minutes, stale-while-revalidate).
- `appMetadataCacheMaxEntries`: `500` packages.
- `followSymlinks`: `false` (safe default to prevent cycles).

---

### 10.2. Prioritized Implementation Roadmap

| Phase | Action Items | Priority | Completion Criteria |
| :--- | :--- | :---: | :--- |
| **Phase 1: Correctness & Critical Fixes** | 1. Fix premature `executor.shutdown()` in `FullyMulticoreFsScanner` (and `FsScanner`) using `AtomicInteger` / `ForkJoinTask` / `coroutineScope`.<br>2. Fix `ScanService.stopScan()`, `Scanner.stop()`, and add cooperative cancellation to `FsScanner` and `AppScanner`.<br>3. Make `UpdateCallback` thread-safe (`AtomicLong` + CAS throttle).<br>4. Remove `result.asJsonString()` from `MainActivity.scanComplete()`. | **P0** | Zero dropped subtrees; prior scans cancel cleanly in < 100ms; Main Thread no longer blocked by JSON serialization. |
| **Phase 2: Core Scanning & UI Throughput** | 1. Remove recursive `getParentPath()` and eager `Uri.fromFile()` from `FsScanner` hot path; pass `File`/`Path` directly and construct `Uri` lazily in UI.<br>2. Add symlink detection (`Files.isSymbolicLink`) and remove per-node `scanDate`.<br>3. Fix `getCalculatedSize(true)` & `mergePartialTree()`, and remove redundant Main-Thread recalculation.<br>4. Optimize `AppScanner` (`ConcurrentLinkedQueue`, drop `GET_META_DATA`, overlap with `FsScanner`). | **P1** | Measurable reduction in heap allocations, GC pauses, and total `Scanner.scan()` wall-clock time via benchmarks. |
| **Phase 3: Caching Architecture & UI Smoothness** | 1. Implement `AppMetadataCache` (`LruCache`) for `RecyclerViewAdapter` (label, icon, enabled).<br>2. Add Single-Flight deduplication in `ScanService`/`Scanner`.<br>3. Fix `SortingUtils` double-reverse and migrate `RecyclerViewAdapter` to `DiffUtil`.<br>4. Implement `VolumeSnapshotCache` (in-memory/disk TTL + invalidation on file deletion). | **P1–P2** | Smooth 60fps scrolling in Apps list; instant rendering when switching volumes or reopening the app. |
| **Phase 4: Observability, Benchmark & Polish** | 1. Restrict `FileLoggerTree` `DEBUG` logging to debug builds.<br>2. Add automated benchmarks (Macrobenchmark + instrumentation counters) covering all 10 metrics.<br>3. Evaluate enabling R8 (`isMinifyEnabled = true`) for release builds. | **P2–P3** | Verified benchmark results across all 7 scenarios with zero functional regressions. |

---

## 11. Post-Implementation Summary & Measured Verification

All four phases of the performance engineering roadmap have been implemented and verified with unit/concurrency/cache regression tests and JVM filesystem benchmarks on Termux (ARM64, OpenJDK 21).

### 11.1. Addressed Findings

| ID | Issue | Resolution Implemented | Status |
| :--- | :--- | :--- | :--- |
| **P0-1** | Premature `executor.shutdown()` dropping subtrees | Replaced with `AtomicInteger activeTasks` + `CountDownLatch` completion barrier in `FullyMulticoreFsScanner` & `FsScanner`; shutdown occurs only in `finally` after traversal completes | **Resolved** |
| **P0-2** | `UpdateCallback` data races & notification storm | Replaced shared primitives with `AtomicLong`, `AtomicInteger`, and CAS-based throttling (`ScanConfig.progressThrottleMs`, default `150ms`) | **Resolved** |
| **P0-3** | Broken cancellation in `ScanService`, `Scanner`, `AppScanner` | Added `SupervisorJob` + `activeJob.cancelAndJoin()` + `@Volatile stopped` + `executor.shutdownNow()` across `ScanService`, `Scanner`, `FsScanner`, `FullyMulticoreFsScanner`, and `AppScanner` | **Resolved** |
| **P0-4** | Full `StorageResult` JSON serialization on Main Thread | Removed `result.asJsonString()` debug log call from `MainActivity.scanComplete()` | **Resolved** |
| **P1-1** | Syscall overhead, $O(\text{depth})$ `getParentPath()`, eager `Uri`/`scanDate` | Migrated `FullyMulticoreFsScanner` to `Files.newDirectoryStream` + `BasicFileAttributes` (`LinkOption.NOFOLLOW_LINKS`), passed `Path` directly, deferred `Uri` construction to `RecyclerViewAdapter`, batched `foundLeaf()` per directory, and removed per-node `System.currentTimeMillis()` | **Resolved** |
| **P1-2** | Stale `getCalculatedSize(true)` after `mergePartialTree()` | Added upward `invalidateSizeCache()` on `mergePartialTree()`, fixed recursive `forceRecalculation` propagation, and switched `MainActivity.updateStaticElements()` to `getCalculatedSize(false)` | **Resolved** |
| **P1-3** | `AppScanner` `CopyOnWriteArrayList`, `GET_META_DATA`, sequential run | Replaced `CopyOnWriteArrayList` with `ConcurrentLinkedQueue`, dropped `PackageManager.GET_META_DATA` flag (`0`), and overlapped `AppScanner` (`CompletableFuture`) with `FsScanner` on primary storage | **Resolved** |
| **P1-4** | Main-thread `PackageManager` Binder IPC in `RecyclerViewAdapter` | Added bounded `AppMetadataCache` (single `getApplicationInfo` call per package caching label, icon, disabled icon, and enabled state) | **Resolved** |
| **P2-1** | `SortingUtils` double-reverse & `RecyclerViewAdapter` recreation | Fixed `SortingUtils.sortItems()` and added `RecyclerViewAdapter.updateItems()` reusing `LinearLayoutManager` & adapter | **Resolved** |
| **P2-2** | Unconditional `Log.DEBUG` file logging | Gated `FileLoggerTree` `DEBUG` level and `Timber.DebugTree()` behind `BuildConfig.DEBUG` (`Log.WARN` in release) | **Resolved** |

### 11.2. Measured Benchmarks (Termux ARM64, Synthetic 2,420-File / 121-Dir Corpus)

| Stage / Configuration | Total Files / Bytes | Avg Duration (ms) | P95 Duration (ms) | Throughput (files/s) | Progress Callbacks | Error Count |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| **Pre-Phase 1 Baseline** (`Uri.fromFile` unmocked + swallowed `Future`s) | 0 / 0 (failed silently) | 59.05 | — | 0 | 0 | — |
| **Phase 1** (P0 fixes, `java.io.File`, per-file callbacks) | 2,420 / 309,760 | 135.80 | — | ~17,820 | 2,420 | 0 |
| **Phase 2** (NIO `BasicFileAttributes`, batched callbacks, lazy `Uri`, `fsConcurrency=4`) | 2,420 / 309,760 | 50.01 | — | ~48,387 | 121 | 0 |
| **Phase 4 Sweep (`workers=1`)** | 2,420 / 309,760 | 445.60 | 366.46 | 5,431 | 121 | 0 |
| **Phase 4 Sweep (`workers=2`)** | 2,420 / 309,760 | 55.18 | 65.01 | 43,853 | 121 | 0 |
| **Phase 4 Sweep (`workers=4`)** | 2,420 / 309,760 | 71.56 | 79.59 | 33,820 | 121 | 0 |
| **Phase 4 Sweep (`workers=8`)** | 2,420 / 309,760 | 46.16 | 49.02 | 52,428 | 121 | 0 |
| **Phase 4 Cache (`VolumeSnapshotCache`, 1 cold + 4 warm)** | 2,420 / 309,760 | — | — | — | — | `hits=4, misses=1, hitRatio=0.80` |

### 11.3. Key Design Decisions & Remaining Limitations
- **Preserved Public API:** All existing constructors and method signatures on `Scanner`, `FsScanner`, `FullyMulticoreFsScanner`, `AppScanner`, `UpdateCallback`, `ResultRepository`, and `StoragePrototype` remain backward-compatible via default parameters and secondary constructors.
- **Configurable Parameters (`ScanConfig`):** `fsConcurrency`, `appConcurrency`, `followSymlinks`, `progressThrottleMs`, `snapshotCacheTtlMs`, `snapshotCacheMaxVolumes`, and `appMetadataCacheMaxEntries` are centralized in `ScanConfig` rather than hard-coded.
- **Remaining Limitations:**
  - `AppScanner` Binder IPC overlap, `AppMetadataCache` UI frame-time (`dumpsys gfxinfo`), and `ScanService` foreground lifecycle were verified by compilation and unit/concurrency tests; on-device Android instrumentation profiling (requiring `MANAGE_EXTERNAL_STORAGE` and `PACKAGE_USAGE_STATS` on a physical/emulator device) was not executed in this headless Termux environment.
  - `isMinifyEnabled = false` (P3-1) in `app/build.gradle.kts` was intentionally left unchanged to avoid altering release packaging/ProGuard behavior without device QA.


### 11.4. Post-Hardening Update (Through Commit `5e30c51`)
Subsequent production hardening addressed all remaining P1 and P2 findings:
- **`SingleFlightDeduplicator` (`27c5b37`, `ccfccca`):** Added `executeSuspend()` using `suspendCancellableCoroutine` so waiter cancellation detaches cleanly without affecting the owner or sibling waiters, removed `inFlight` entries before completing futures, and unwrapped root exceptions.
- **`AppMetadataCache` + `RecyclerViewAdapter` + `MainActivity` (`27c5b37`, `ccfccca`):** Eliminated Main-Thread Binder IPC on `StorageType.APP` binding via non-blocking `getCached()` + `loadAsync()` with `boundPackageName` recycling protection, `prefetch()` on `APP_COLLECTION`, `onTrimMemory()` memory eviction, and `ACTION_PACKAGE_*` broadcast invalidation.
- **Symlink Cycle Safety (`27c5b37`):** Added POSIX `fileKey()` (device/inode) + `toRealPath()` fallback cycle/duplicate guard in `FullyMulticoreFsScanner` and `FsScanner` when `followSymlinks = true`.
- **Lifecycle & Release Readiness (`5e30c51`):** Replaced the dynamic `BroadcastReceiver` in `NotificationUtils` with manifest-declared `ErrorCopyReceiver`, suppressed stale `SCAN_ABORTED` flicker via `ScanService.resolveScanOutcome()` + `UpdateCallback.deactivate()`, and added R8 keep rules to `app/proguard-rules.pro` (`isMinifyEnabled = false` retained until live-device release APK verification).
- **Android 16 (SDK 36) FUSE Validation (`/storage/emulated/0/Pictures`, 1,966 files / 156,264,494 bytes):** Matched `Files.walkFileTree` manifest 100% with `errors=0`; `workers=4` (`199.34 ms`) outperformed `workers=1` (`430.48 ms`), `workers=2` (`229.19 ms`), and `workers=8` (`202.32 ms`).
