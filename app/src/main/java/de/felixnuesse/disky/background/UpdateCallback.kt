package de.felixnuesse.disky.background

import android.content.Context
import android.content.Intent
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import de.felixnuesse.disky.R
import de.felixnuesse.disky.background.ScanService.Companion.SCAN_PROGRESSED
import de.felixnuesse.disky.scanner.ScanConfig
import de.felixnuesse.disky.scanner.ScannerCallback
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class UpdateCallback(
    private var mContext: Context,
    private val throttleIntervalMs: Long = ScanConfig().progressThrottleMs
) : ScannerCallback {

    constructor(mContext: Context) : this(mContext, ScanConfig().progressThrottleMs)

    private val appContext = mContext.applicationContext
    private var notificationUtils = NotificationUtils(appContext)
    private val processedSize = AtomicLong(0L)
    private val lastReportedPercentage = AtomicInteger(0)
    @Volatile
    private var maxSize = 0L
    @Volatile
    private var deactivated = false

    private val foundLeafLastAction = AtomicLong(System.currentTimeMillis())
    private val currentlyScanningLastAction = AtomicLong(System.currentTimeMillis())

    fun deactivate() {
        deactivated = true
    }

    fun isDeactivated(): Boolean = deactivated

    override fun setMaxSize(totalSpace: Long) {
        if (deactivated) return
        maxSize = totalSpace
    }

    override fun currentlyScanning(item: String) {
        if (deactivated) return
        val now = System.currentTimeMillis()
        val prev = currentlyScanningLastAction.get()
        if ((now - prev) < throttleIntervalMs || !currentlyScanningLastAction.compareAndSet(prev, now)) {
            return
        }
        if (deactivated) return

        val currentPct = lastReportedPercentage.get()
        val shorttext = appContext.getString(R.string.foreground_service_notification_short_message, currentPct)
        val longtext = appContext.getString(
            R.string.foreground_service_notification_long_message,
            currentPct,
            item
        )

        notificationUtils.updateOngoing(shorttext, longtext)
    }

    override fun foundLeaf(size: Long) {
        if (deactivated) return
        val newTotal = processedSize.addAndGet(size)
        val total = maxSize
        if (total <= 0L) return

        val perc = ((newTotal.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        val now = System.currentTimeMillis()
        val prevTime = foundLeafLastAction.get()

        if (perc != 100 && (now - prevTime) < throttleIntervalMs) {
            return
        }
        if (perc != 100 && !foundLeafLastAction.compareAndSet(prevTime, now)) {
            return
        }
        if (deactivated) return

        val prevPerc = lastReportedPercentage.get()
        if (perc != prevPerc && lastReportedPercentage.compareAndSet(prevPerc, perc)) {
            val progress = Intent(SCAN_PROGRESSED)
            progress.putExtra(SCAN_PROGRESSED, perc)
            LocalBroadcastManager.getInstance(appContext).sendBroadcast(progress)
        }
    }
}
