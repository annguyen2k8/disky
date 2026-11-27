package de.felixnuesse.disky

import de.felixnuesse.disky.background.ErrorCopyReceiver
import de.felixnuesse.disky.background.ScanService
import de.felixnuesse.disky.scanner.ScanConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2HardeningTest {

    @Test
    fun scanService_resolveScanOutcome_suppressesAbortedWhenSuperseded() {
        val run1 = 1001L
        val run2 = 2002L

        assertEquals(
            ScanService.ScanOutcome.COMPLETED,
            ScanService.resolveScanOutcome(currentRunId = run1, thisRunId = run1, hasResult = true)
        )
        assertEquals(
            ScanService.ScanOutcome.ABORTED,
            ScanService.resolveScanOutcome(currentRunId = run1, thisRunId = run1, hasResult = false)
        )
        assertEquals(
            ScanService.ScanOutcome.ABORTED,
            ScanService.resolveScanOutcome(currentRunId = 0L, thisRunId = run1, hasResult = false)
        )
        assertEquals(
            ScanService.ScanOutcome.ABORTED,
            ScanService.resolveScanOutcome(currentRunId = 0L, thisRunId = run1, hasResult = true)
        )

        // When superseded by run2, run1 must never emit SCAN_ABORTED regardless of partial/null result
        assertEquals(
            ScanService.ScanOutcome.SUPERSEDED,
            ScanService.resolveScanOutcome(currentRunId = run2, thisRunId = run1, hasResult = false)
        )
        assertEquals(
            ScanService.ScanOutcome.SUPERSEDED,
            ScanService.resolveScanOutcome(currentRunId = run2, thisRunId = run1, hasResult = true)
        )
    }

    @Test
    fun errorCopyReceiver_constantsAndPublicContract() {
        assertEquals("de.felixnuesse.disky.background.ACTION_COPY_ERROR", ErrorCopyReceiver.ERROR_COPY_INTENT_ACTION)
        assertEquals("EXTRA_STACKTRACE", ErrorCopyReceiver.EXTRA_STACKTRACE)
    }

    @Test
    fun scanConfig_defaultsPreserveSafeBounds() {
        val cfg = ScanConfig()
        assertTrue(cfg.fsConcurrency in 1..4)
        assertTrue(cfg.appConcurrency in 1..4)
        assertFalse(cfg.followSymlinks)
        assertEquals(150L, cfg.progressThrottleMs)
        assertEquals(300_000L, cfg.snapshotCacheTtlMs)
        assertEquals(3, cfg.snapshotCacheMaxVolumes)
        assertEquals(500, cfg.appMetadataCacheMaxEntries)
    }
}
