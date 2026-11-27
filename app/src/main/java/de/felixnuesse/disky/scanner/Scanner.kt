package de.felixnuesse.disky.scanner

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Context.STORAGE_SERVICE
import android.content.Context.STORAGE_STATS_SERVICE
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import de.felixnuesse.disky.R
import de.felixnuesse.disky.extensions.getFreeSpace
import de.felixnuesse.disky.extensions.getTotalSpace
import de.felixnuesse.disky.extensions.tag
import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageResult
import timber.log.Timber
import java.util.concurrent.CompletableFuture

class Scanner(
    private var mContext: Context,
    private var callback: ScannerCallback?,
    private val config: ScanConfig = ScanConfig()
) {

    constructor(mContext: Context, callback: ScannerCallback?) : this(mContext, callback, ScanConfig())

    private var storageStatsManager = mContext.getSystemService(STORAGE_STATS_SERVICE) as StorageStatsManager
    private var storageManager = mContext.getSystemService(STORAGE_SERVICE) as StorageManager

    @Volatile
    private var fsScanner: ScannerInterface? = null
    @Volatile
    private var appScanner: AppScanner? = null
    @Volatile
    private var stopped = false
    private var lastTimestamp = System.currentTimeMillis()

    fun printRuntimeTime(additionalLabel: String = "") {
        val took = System.currentTimeMillis() - lastTimestamp
        Timber.tag(tag()).e("Scannertime: $took ms (label='$additionalLabel')")
        lastTimestamp = System.currentTimeMillis()
    }

    fun stop() {
        stopped = true
        fsScanner?.stop()
        appScanner?.stop()
    }

    fun scan(storage: String, subpath: String?): StorageResult? {
        lastTimestamp = System.currentTimeMillis()
        val selectedStorage = findStorageByNameOrUUID(storage)
        val rootElement: StoragePrototype?

        callback?.setMaxSize(getTotalSpace(storageStatsManager, selectedStorage))
        val subfolder = subpath?.replace(selectedStorage.directory!!.absolutePath + "/", "") ?: ""

        fsScanner = FullyMulticoreFsScanner(callback, config)
        if (selectedStorage.directory == null) {
            Timber.tag(tag()).e("There was an error loading data!")
            return null
        }
        printRuntimeTime("startup and prep")

        val isAppFolderUpdate = subfolder.isBlank() || subfolder == mContext.getString(R.string.apps)
        val shouldScanApps = selectedStorage.isPrimary && isAppFolderUpdate

        // Overlap AppScanner (Binder IPC-bound) with FsScanner (Filesystem I/O-bound)
        val appFuture = if (shouldScanApps) {
            val scanner = AppScanner(mContext, callback, config)
            appScanner = scanner
            CompletableFuture.supplyAsync {
                val nowMulti = System.currentTimeMillis()
                val branch = scanner.scanAppsToBranch(selectedStorage)
                Timber.tag(tag()).e("Time: ${System.currentTimeMillis() - nowMulti} ms (AppScanner)")
                branch
            }
        } else {
            null
        }

        rootElement = fsScanner?.scan(selectedStorage.directory!!, subfolder)
        if (stopped) {
            appFuture?.cancel(true)
            return null
        }
        printRuntimeTime("fs scan")

        if (appFuture != null && rootElement != null) {
            val appBranch = appFuture.get()
            if (stopped) {
                return null
            }
            if (appBranch != null) {
                rootElement.addChildren(appBranch)
            }
        }
        printRuntimeTime("app scan")

        if (selectedStorage.isPrimary && rootElement != null && subfolder.isBlank()) {
            SystemScanner(mContext, callback)
                .scanApps(
                    rootElement,
                    getTotalSpace(storageStatsManager, selectedStorage),
                    getFreeSpace(storageStatsManager, selectedStorage)
                )
            if (stopped) {
                return null
            }
        }
        printRuntimeTime("sys scan")

        val result = StorageResult()
        result.scannedVolume = selectedStorage
        result.rootElement = rootElement
        result.free = getFreeSpace(storageStatsManager, selectedStorage)
        result.used = rootElement?.getCalculatedSize(true) ?: 0
        result.total = getTotalSpace(storageStatsManager, selectedStorage)
        result.isPartialScan = subfolder.isNotBlank()
        printRuntimeTime("res prep")
        return result
    }

    private fun findStorageByNameOrUUID(name: String): StorageVolume {
        storageManager.storageVolumes.forEach {
            if ((name == it.getDescription(mContext)) or (name == it.uuid.toString())) {
                return it
            }
        }

        val msg = "We could not determine the used storage with name: $name. This is a fatal error!"
        Timber.tag(tag()).e(msg)
        throw RuntimeException(msg)
    }
}
