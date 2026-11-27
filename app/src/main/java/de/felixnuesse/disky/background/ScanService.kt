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

    private lateinit var notificationUtils: NotificationUtils
    private val serviceRunId = AtomicLong(0L)
    private var startedScan: Long = 0

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var activeJob: Job? = null
    @Volatile
    private var activeScanner: Scanner? = null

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
        val thisServiceRunId = System.nanoTime()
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
                finishService()
                return@launch
            }

            val cacheKey = ScanCacheKey(storageToScan, subfolder)
            if (forceRefresh) {
                snapshotCache.invalidateStorage(storageToScan)
            } else {
                val cached = snapshotCache.getIfFresh(cacheKey)
                if (cached != null) {
                    ResultRepository.postResult(cached)
                    LocalBroadcastManager.getInstance(context).sendBroadcast(Intent(SCAN_COMPLETE))
                    finishService()
                    return@launch
                }
            }

            try {
                val callback = UpdateCallback(applicationContext)
                val scanner = Scanner(context, callback, config)
                activeScanner = scanner

                val result = deduplicator.executeSuspend(cacheKey) {
                    scanner.scan(storageToScan, subfolder)
                }
                Timber.tag(tag()).e(
                    "Scanning took: ${System.currentTimeMillis() - now}ms ${wasStopped(thisServiceRunId)}"
                )
                if (wasStopped(thisServiceRunId) || result == null) {
                    val resultIntent = Intent(SCAN_ABORTED)
                    LocalBroadcastManager.getInstance(context).sendBroadcast(resultIntent)
                    Timber.tag(tag()).e("Scan was prematurely stopped!")
                } else {
                    snapshotCache.put(cacheKey, result)
                    ResultRepository.postResult(result)
                    val resultIntent = Intent(SCAN_COMPLETE)
                    LocalBroadcastManager.getInstance(context).sendBroadcast(resultIntent)
                }
            } catch (e: Exception) {
                if (!wasStopped(thisServiceRunId)) {
                    notificationUtils.showErrorNotification(e)
                }
                val resultIntent = Intent(SCAN_ABORTED)
                LocalBroadcastManager.getInstance(context).sendBroadcast(resultIntent)
            } finally {
                activeScanner = null
            }

            Timber.tag(tag()).e("Scanning took: ${System.currentTimeMillis() - startedScan}ms")
            if (!wasStopped(thisServiceRunId)) {
                finishService()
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

    private fun stopActiveScannerOnly() {
        Timber.tag(tag()).e("Stop Scan!")
        serviceRunId.set(0L)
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
