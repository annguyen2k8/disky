package de.felixnuesse.disky.cache

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class AppMetadata(
    val label: String,
    val icon: Drawable?,
    val disabledIcon: Drawable?,
    val isEnabled: Boolean
)

class AppMetadataCache(
    private val maxEntries: Int = 500,
    private val executor: ExecutorService = defaultExecutor
) {

    private val lock = ReentrantLock()
    private val cache = object : LinkedHashMap<String, AppMetadata>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AppMetadata>?): Boolean {
            return size > maxEntries.coerceAtLeast(1)
        }
    }

    private val inFlight = ConcurrentHashMap<String, CompletableFuture<AppMetadata>>()
    private val receiverRegistered = AtomicBoolean(false)
    private var packageReceiver: BroadcastReceiver? = null

    fun getCached(packageName: String): AppMetadata? {
        return lock.withLock { cache[packageName] }
    }

    fun get(packageName: String, context: Context): AppMetadata {
        return getOrLoadFuture(packageName) { loadFromPackageManager(packageName, context) }.get()
    }

    fun loadAsync(
        packageName: String,
        context: Context,
        onLoaded: (AppMetadata) -> Unit
    ): CompletableFuture<AppMetadata> {
        return loadAsyncWithLoader(packageName, { loadFromPackageManager(packageName, context) }, onLoaded)
    }

    fun loadAsyncWithLoader(
        packageName: String,
        loader: (String) -> AppMetadata,
        onLoaded: ((AppMetadata) -> Unit)? = null
    ): CompletableFuture<AppMetadata> {
        getCached(packageName)?.let { cached ->
            onLoaded?.invoke(cached)
            return CompletableFuture.completedFuture(cached)
        }
        val future = getOrLoadFuture(packageName) { loader(packageName) }
        if (onLoaded != null) {
            future.thenAccept { meta -> onLoaded(meta) }
        }
        return future
    }

    fun prefetch(packageNames: Collection<String>, context: Context) {
        for (pkg in packageNames) {
            if (getCached(pkg) == null) {
                loadAsync(pkg, context) {}
            }
        }
    }

    private fun getOrLoadFuture(
        packageName: String,
        loader: () -> AppMetadata
    ): CompletableFuture<AppMetadata> {
        getCached(packageName)?.let { return CompletableFuture.completedFuture(it) }

        val newFuture = CompletableFuture<AppMetadata>()
        val existing = inFlight.putIfAbsent(packageName, newFuture)
        if (existing != null) {
            return existing
        }

        try {
            executor.submit {
                try {
                    val loaded = getCached(packageName) ?: loader().also { meta ->
                        lock.withLock {
                            cache[packageName] = meta
                        }
                    }
                    inFlight.remove(packageName, newFuture)
                    newFuture.complete(loaded)
                } catch (t: Throwable) {
                    inFlight.remove(packageName, newFuture)
                    newFuture.completeExceptionally(t)
                } finally {
                    inFlight.remove(packageName, newFuture)
                }
            }
        } catch (t: Throwable) {
            inFlight.remove(packageName, newFuture)
            newFuture.completeExceptionally(t)
        }
        return newFuture
    }

    fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> clear()
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> trimToSize(size() / 2)
        }
    }

    fun trimToSize(targetSize: Int) {
        val boundedTarget = targetSize.coerceAtLeast(0)
        lock.withLock {
            val iterator = cache.entries.iterator()
            while (cache.size > boundedTarget && iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    fun registerPackageReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) {
            return
        }
        val appContext = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart
                if (!pkg.isNullOrBlank()) {
                    onPackageChanged(pkg)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        packageReceiver = receiver
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun unregisterPackageReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(true, false)) {
            return
        }
        val receiver = packageReceiver ?: return
        packageReceiver = null
        try {
            context.applicationContext.unregisterReceiver(receiver)
        } catch (_: IllegalArgumentException) {
            // Receiver already unregistered
        }
    }

    fun onPackageChanged(packageName: String) {
        invalidate(packageName)
    }

    fun invalidate(packageName: String) {
        lock.withLock {
            cache.remove(packageName)
        }
    }

    fun clear() {
        lock.withLock {
            cache.clear()
        }
    }

    fun size(): Int = lock.withLock { cache.size }

    fun inFlightCount(): Int = inFlight.size

    private fun loadFromPackageManager(packageName: String, context: Context): AppMetadata {
        val pm = context.packageManager
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(info).toString()
            val enabled = info.enabled
            val icon = info.loadIcon(pm)
            val disabledIcon = if (!enabled && icon != null) {
                val mutated = icon.constantState?.newDrawable()?.mutate() ?: icon
                val matrix = ColorMatrix().apply { setSaturation(0f) }
                mutated.colorFilter = ColorMatrixColorFilter(matrix)
                mutated
            } else {
                null
            }
            AppMetadata(label = label, icon = icon, disabledIcon = disabledIcon, isEnabled = enabled)
        } catch (_: PackageManager.NameNotFoundException) {
            AppMetadata(label = packageName, icon = null, disabledIcon = null, isEnabled = true)
        }
    }

    companion object {
        private val threadId = AtomicInteger(1)
        private val defaultExecutor: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "disky-app-meta-${threadId.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        val shared = AppMetadataCache()
    }
}
