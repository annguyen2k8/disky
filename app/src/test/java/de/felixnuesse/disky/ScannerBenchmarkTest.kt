package de.felixnuesse.disky

import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.scanner.FullyMulticoreFsScanner
import de.felixnuesse.disky.scanner.ScannerCallback
import org.junit.Assert.assertTrue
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
                val file = File(dir, "file_${currentDepth}_$f.bin")
                file.writeBytes(payload)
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
        var files = 0
        var dirs = 0
        if (node.storageType == StorageType.FILE) {
            files = 1
        } else {
            dirs = 1
            for (child in node.getChildren()) {
                val (f, d) = countNodes(child)
                files += f
                dirs += d
            }
        }
        return files to dirs
    }

    @Test
    fun benchmarkAndCompletenessBaseline() {
        val tempRoot = Files.createTempDirectory("disky_bench_").toFile()
        try {
            // depth 4, 3 dirs/level -> 1 + 3 + 9 + 27 + 81 = 121 dirs, 20 files/dir = 2420 files
            val (expectedFiles, expectedBytes) = createSyntheticTree(tempRoot, depth = 4, dirsPerLevel = 3, filesPerDir = 20, fileSizeBytes = 128)
            val callbackLeaves = AtomicInteger(0)
            val callback = object : ScannerCallback {
                override fun setMaxSize(totalSpace: Long) {}
                override fun currentlyScanning(item: String) {}
                override fun foundLeaf(size: Long) {
                    callbackLeaves.incrementAndGet()
                }
            }

            val rt = Runtime.getRuntime()
            System.gc()
            val memBefore = rt.totalMemory() - rt.freeMemory()
            val startNs = System.nanoTime()

            val scanner = FullyMulticoreFsScanner(callback)
            val rootNode = scanner.scan(tempRoot, "")
            val actualBytes = rootNode.getCalculatedSize(true)

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            val memAfter = rt.totalMemory() - rt.freeMemory()
            val (actualFiles, actualDirs) = countNodes(rootNode)

            println("PHASE1_BENCH: expectedFiles=$expectedFiles actualFiles=$actualFiles actualDirs=$actualDirs expectedBytes=$expectedBytes actualBytes=$actualBytes callbackLeaves=${callbackLeaves.get()} elapsedMs=$elapsedMs memDeltaKB=${(memAfter - memBefore) / 1024}")
            org.junit.Assert.assertEquals("Missing files in scan", expectedFiles, actualFiles)
            org.junit.Assert.assertEquals("Byte mismatch in scan", expectedBytes, actualBytes)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
