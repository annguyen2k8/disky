package de.felixnuesse.disky.scanner

/**
 * Configurable parameters for scanning, concurrency, and caching.
 */
data class ScanConfig(
    val fsConcurrency: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    val appConcurrency: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    val followSymlinks: Boolean = false,
    val progressThrottleMs: Long = 150L,
    val snapshotCacheTtlMs: Long = 300_000L,
    val snapshotCacheMaxVolumes: Int = 3,
    val appMetadataCacheMaxEntries: Int = 500
)
