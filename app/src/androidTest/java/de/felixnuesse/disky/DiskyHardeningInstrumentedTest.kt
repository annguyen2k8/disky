package de.felixnuesse.disky

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.felixnuesse.disky.background.ErrorCopyReceiver
import de.felixnuesse.disky.background.UpdateCallback
import de.felixnuesse.disky.cache.AppMetadataCache
import de.felixnuesse.disky.scanner.FullyMulticoreFsScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DiskyHardeningInstrumentedTest {

    @Test
    fun appMetadataCache_loadsSelfPackageAndRespondsToTrimAndInvalidation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = AppMetadataCache(maxEntries = 16)
        val meta = cache.loadAsync(context.packageName, context) {}
            .get(5, TimeUnit.SECONDS)

        assertNotNull(meta.label)
        assertTrue(meta.isEnabled)
        assertNotNull(cache.getCached(context.packageName))

        cache.onPackageChanged(context.packageName)
        assertNull(cache.getCached(context.packageName))

        cache.loadAsync(context.packageName, context) {}.get(5, TimeUnit.SECONDS)
        cache.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_MODERATE)
        assertEquals(0, cache.size())
    }

    @Test
    fun updateCallback_deactivatesCleanlyAgainstAndroidContext() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val callback = UpdateCallback(context, throttleIntervalMs = 50L)
        callback.setMaxSize(1000L)
        callback.foundLeaf(250L)
        assertFalse(callback.isDeactivated())

        callback.deactivate()
        assertTrue(callback.isDeactivated())
        callback.currentlyScanning("/storage/emulated/0")
        callback.foundLeaf(750L)
    }

    @Test
    fun errorCopyReceiver_copiesStacktraceToClipboard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val receiver = ErrorCopyReceiver()
        val intent = Intent(ErrorCopyReceiver.ERROR_COPY_INTENT_ACTION).apply {
            putExtra(ErrorCopyReceiver.EXTRA_STACKTRACE, "SampleDiskyStacktrace")
        }
        receiver.onReceive(context, intent)

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip: ClipData? = clipboard.primaryClip
        assertNotNull(clip)
        assertEquals("SampleDiskyStacktrace", clip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun scanner_scansAppInternalFilesDirOnAndroidRuntime() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.filesDir, "qa_scan_probe").apply { mkdirs() }
        try {
            File(dir, "probe.dat").writeBytes(ByteArray(256))
            val scanner = FullyMulticoreFsScanner(null)
            val root = scanner.scan(dir, "")
            assertEquals(256L, root.getCalculatedSize(true))
            assertEquals(0, scanner.errorCount.get())
        } finally {
            dir.deleteRecursively()
        }
    }
}
