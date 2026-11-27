package de.felixnuesse.disky

import de.felixnuesse.disky.cache.ScanCacheKey
import de.felixnuesse.disky.cache.VolumeSnapshotCache
import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageResult
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.scanner.FullyMulticoreFsScanner
import de.felixnuesse.disky.scanner.ScanConfig
import de.felixnuesse.disky.scanner.ScannerCallback
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class ScannerBenchmarkTest {

    private fun createSyntheticTree(root: File, depth: Int, dirsPerLevel: Int, filesPerDir: Int, fileSizeBytes: Int): Pair<Int, Long> {
        var totalFiles = 0
        var totalBytes = 0L
        val payload = ByteArray(fileSizeBytes) { 0x41 }

        fun populate(dir: File, currentDepth: Int) {
            for (f in 0 until filesPerDir) {
                File(dir, "file_${currentDepth}_$f.bin").writeBytes(payload)
                totalFiles++
                totalBytes += fileSizeBytes
            }
            if (currentDepth < depth) {
                for (d in 0 until dirsPerLevel) {
                    val sub = File(dir, "dir_${currentDepth}_$d")
                    sub.mkdirs()
                    populate(sub, currentDepth + 1)
                }
            }
        }
        populate(root, 0)
        return totalFiles to totalBytes
    }

    private fun countNodes(node: StoragePrototype): Pair<Int, Int> {
        if (node.storageType == StorageType.FILE) {
            return 1 to 0
        }
        var files = 0
        var dirs = 1
        for (child in node.getChildren()) {
            val (f, d) = countNodes(child)
            files += f
            dirs += d
        }
        return files to dirs
    }

    @Test
    fun benchmarkFinalWorkerSweepAndCache() {
        val tempRoot = Files.createTempDirectory("disky_bench_").toFile()
        try {
            // 121 dirs, 2420 files
            val (expectedFiles, expectedBytes) = createSyntheticTree(tempRoot, depth = 4, dirsPerLevel = 3, filesPerDir = 20, fileSizeBytes = 128)
            val callbackCalls = AtomicInteger(0)
            val callback = object : ScannerCallback {
                override fun setMaxSize(totalSpace: Long) {}
                override fun currentlyScanning(item: String) {}
                override fun foundLeaf(size: Long) {
                    callbackCalls.incrementAndGet()
                }
            }

            // Warmup
            FullyMulticoreFsScanner(null, ScanConfig(fsConcurrency = 4)).scan(tempRoot, "")

            for (workers in listOf(1, 2, 4, 8)) {
                val latencies = mutableListOf<Double>()
                var lastFiles = 0
                var lastBytes = 0L
                val rt = Runtime.getRuntime()
                System.gc()
                val memBefore = rt.totalMemory() - rt.freeMemory()

                repeat(5) {
                    callbackCalls.set(0)
                    val startNs = System.nanoTime()
                    val scanner = FullyMulticoreFsScanner(callback, ScanConfig(fsConcurrency = workers))
                    val rootNode = scanner.scan(tempRoot, "")
                    lastBytes = rootNode.getCalculatedSize(true)
                    latencies.add((System.nanoTime() - startNs) / 1_000_000.0)
                    lastFiles = countNodes(rootNode).first
                    assertEquals(0, scanner.errorCount.get())
                }
                val memAfter = rt.totalMemory() - rt.freeMemory()
                latencies.sort()
                val avgMs = latencies.average()
                val p95Ms = latencies[((latencies.size - 1) * 0.95).toInt()]
                val filesPerSec = expectedFiles / (avgMs / 1000.0)
                println("BENCH_SWEEP workers=$workers files=$lastFiles bytes=$lastBytes avgMs=${"%.2f".format(avgMs)} p95Ms=${"%.2f".format(p95Ms)} filesPerSec=${"%.0f".format(filesPerSec)} memDeltaKB=${(memAfter - memBefore) / 1024} callbacks=${callbackCalls.get()}")
                assertEquals(expectedFiles, lastFiles)
                assertEquals(expectedBytes, lastBytes)
            }

            // Cache hit ratio check (1 cold miss + 4 warm hits)
            val cache = VolumeSnapshotCache(maxEntries = 3, ttlMs = 300_000L)
            val key = ScanCacheKey("Internal", "")
            repeat(5) {
                val cached = cache.getIfFresh(key)
                if (cached == null) {
                    val root = FullyMulticoreFsScanner(null).scan(tempRoot, "")
                    cache.put(key, StorageResult().apply { rootElement = root; used = root.getCalculatedSize(true) })
                }
            }
            println("BENCH_CACHE hits=${cache.hits.get()} misses=${cache.misses.get()} hitRatio=${"%.2f".format(cache.hitRatio())}")
            assertEquals(4L, cache.hits.get())
            assertEquals(1L, cache.misses.get())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
