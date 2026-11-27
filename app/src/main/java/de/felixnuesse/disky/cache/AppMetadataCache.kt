package de.felixnuesse.disky.cache

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.Drawable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class AppMetadata(
    val label: String,
    val icon: Drawable?,
    val disabledIcon: Drawable?,
    val isEnabled: Boolean
)

class AppMetadataCache(private val maxEntries: Int = 500) {

    private val lock = ReentrantLock()
    private val cache = object : LinkedHashMap<String, AppMetadata>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AppMetadata>?): Boolean {
            return size > maxEntries.coerceAtLeast(1)
        }
    }

    fun get(packageName: String, context: Context): AppMetadata {
        lock.withLock {
            cache[packageName]?.let { return it }
        }
        val loaded = loadFromPackageManager(packageName, context)
        lock.withLock {
            cache[packageName] = loaded
        }
        return loaded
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
        val shared = AppMetadataCache()
    }
}
