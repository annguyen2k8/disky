package de.felixnuesse.disky.background

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import de.felixnuesse.disky.R
import de.felixnuesse.disky.background.NotificationUtils.Companion.FOREGROUND_NOTIFICATION_ID
import de.felixnuesse.disky.cache.ScanCacheKey
import de.felixnuesse.disky.cache.SingleFlightDeduplicator
import de.felixnuesse.disky.cache.VolumeSnapshotCache
import de.felixnuesse.disky.extensions.tag
import de.felixnuesse.disky.model.StorageResult
import de.felixnuesse.disky.scanner.ResultRepository
import de.felixnuesse.disky.scanner.ScanConfig
import de.felixnuesse.disky.scanner.Scanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong


class ScanService : Service() {

    enum class ScanOutcome {
        COMPLETED,
        ABORTED,
        SUPERSEDED
    }

    private lateinit var notificationUtils: NotificationUtils
    private val serviceRunId = AtomicLong(0L)
    private var startedScan: Long = 0

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var activeJob: Job? = null
    @Volatile
    private var activeScanner: Scanner? = null
    @Volatile
    private var activeCallback: UpdateCallback? = null

    companion object {
        val SCAN_STORAGE = "SCAN_STORAGE"
        val SCAN_SUBDIR = "SCAN_SUBDIR"
        val SCAN_FORCE_REFRESH = "SCAN_FORCE_REFRESH"
        val SCAN_COMPLETE = "SCAN_COMPLETE"
        val SCAN_ABORTED = "SCAN_ABORTED"
        val SCAN_REFRESH_REQUESTED = "SCAN_REFRESH_REQUESTED"
        val SCAN_PROGRESSED = "SCAN_PROGRESSED"

        private val config = ScanConfig()
        val snapshotCache = VolumeSnapshotCache(
            maxEntries = config.snapshotCacheMaxVolumes,
            ttlMs = config.snapshotCacheTtlMs
        )
        private val deduplicator = SingleFlightDeduplicator<ScanCacheKey, StorageResult?>()

        /**
         * Resolves whether an exiting scan run should report completion, emit SCAN_ABORTED,
         * or stay silent because a newer scan run has already superseded it.
         */
        fun resolveScanOutcome(
            currentRunId: Long,
            thisRunId: Long,
            hasResult: Boolean
        ): ScanOutcome {
            if (currentRunId != 0L && currentRunId != thisRunId) {
                return ScanOutcome.SUPERSEDED
            }
            if (currentRunId == 0L || !hasResult) {
                return ScanOutcome.ABORTED
            }
            return ScanOutcome.COMPLETED
        }
    }

    override fun onBind(p0: Intent?): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        notificationUtils = NotificationUtils(applicationContext)

        val message = getString(R.string.foreground_service_notification_starting_message)
        val notification = notificationUtils.getNotification(message, message).build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FOREGROUND_NOTIFICATION_ID, notification)
        }

        startedScan = System.currentTimeMillis()
        val thisServiceRunId = System.nanoTime().let { if (it == 0L) 1L else it }
        val previousJob = activeJob
        if (serviceRunId.get() != 0L) {
            stopActiveScannerOnly()
        }
        serviceRunId.set(thisServiceRunId)

        val context = this
        activeJob = serviceScope.launch {
            previousJob?.cancelAndJoin()
            if (wasStopped(thisServiceRunId)) {
                return@launch
            }

            val now = System.currentTimeMillis()
            val storageToScan = intent?.getStringExtra(SCAN_STORAGE)
            val subfolder = intent?.getStringExtra(SCAN_SUBDIR) ?: ""
            val forceRefresh = intent?.getBooleanExtra(SCAN_FORCE_REFRESH, false) ?: false
            if (storageToScan.isNullOrBlank()) {
                Timber.tag(tag()).e("No valid storage name was provided!")
                if (!isSuperseded(thisServiceRunId)) {
                    finishService()
                }
                return@launch
            }

            val cacheKey = ScanCacheKey(storageToScan, subfolder)
            if (forceRefresh) {
                snapshotCache.invalidateStorage(storageToScan)
            } else {
                val cached = snapshotCache.getIfFresh(cacheKey)
                if (cached != null) {
                    if (!wasStopped(thisServiceRunId)) {
                        ResultRepository.postResult(cached)
                        LocalBroadcastManager.getInstance(context).sendBroadcast(Intent(SCAN_COMPLETE))
                        finishService()
                    }
                    return@launch
                }
            }

            var result: StorageResult? = null
            var error: Exception? = null
            try {
                val callback = UpdateCallback(applicationContext)
                activeCallback = callback
                val scanner = Scanner(context, callback, config)
                activeScanner = scanner

                result = deduplicator.executeSuspend(cacheKey) {
                    scanner.scan(storageToScan, subfolder)
                }
                Timber.tag(tag()).e(
                    "Scanning took: ${System.currentTimeMillis() - now}ms ${wasStopped(thisServiceRunId)}"
                )
            } catch (_: CancellationException) {
                // Handled below via resolveScanOutcome
            } catch (e: Exception) {
                error = e
            } finally {
                activeCallback?.deactivate()
                activeCallback = null
                activeScanner = null
            }

            when (resolveScanOutcome(serviceRunId.get(), thisServiceRunId, result != null && error == null)) {
                ScanOutcome.SUPERSEDED -> {
                    Timber.tag(tag()).e("Scan $thisServiceRunId superseded by newer scan; suppressing stale callbacks.")
                }
                ScanOutcome.ABORTED -> {
                    if (error != null && !wasStopped(thisServiceRunId)) {
                        notificationUtils.showErrorNotification(error)
                    }
                    LocalBroadcastManager.getInstance(context).sendBroadcast(Intent(SCAN_ABORTED))
                    Timber.tag(tag()).e("Scan was prematurely stopped!")
                    finishService()
                }
                ScanOutcome.COMPLETED -> {
                    val completedResult = result!!
                    snapshotCache.put(cacheKey, completedResult)
                    ResultRepository.postResult(completedResult)
                    LocalBroadcastManager.getInstance(context).sendBroadcast(Intent(SCAN_COMPLETE))
                    Timber.tag(tag()).e("Scanning took: ${System.currentTimeMillis() - startedScan}ms")
                    finishService()
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        stopScan()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun wasStopped(id: Long): Boolean {
        return serviceRunId.get() != id
    }

    private fun isSuperseded(id: Long): Boolean {
        val current = serviceRunId.get()
        return current != 0L && current != id
    }

    private fun stopActiveScannerOnly() {
        Timber.tag(tag()).e("Stop Scan!")
        serviceRunId.set(0L)
        activeCallback?.deactivate()
        activeScanner?.stop()
    }

    private fun stopScan() {
        stopActiveScannerOnly()
        activeJob?.cancel()
        finishService()
    }

    private fun finishService() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (::notificationUtils.isInitialized) {
            notificationUtils.cancelOngoing()
        }
    }
}
