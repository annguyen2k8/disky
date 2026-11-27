package de.felixnuesse.disky

import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.scanner.FsScanner
import de.felixnuesse.disky.scanner.FullyMulticoreFsScanner
import de.felixnuesse.disky.scanner.ScannerCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Phase1ConcurrencyTest {

    private fun createTree(root: File, depth: Int, dirsPerLevel: Int, filesPerDir: Int, fileSize: Int): Pair<Int, Long> {
        var totalFiles = 0
        var totalBytes = 0L
        val payload = ByteArray(fileSize) { 0x5A }

        fun populate(dir: File, d: Int) {
            for (f in 0 until filesPerDir) {
                File(dir, "f_${d}_$f.dat").writeBytes(payload)
                totalFiles++
                totalBytes += fileSize
            }
            if (d < depth) {
                for (i in 0 until dirsPerLevel) {
                    val sub = File(dir, "d_${d}_$i")
                    sub.mkdirs()
                    populate(sub, d + 1)
                }
            }
        }
        populate(root, 0)
        return totalFiles to totalBytes
    }

    private fun countTree(node: StoragePrototype): Triple<Int, Int, Long> {
        if (node.storageType == StorageType.FILE) {
            return Triple(1, 0, node.getCalculatedSize())
        }
        var files = 0
        var dirs = 1
        var bytes = 0L
        for (child in node.getChildren()) {
            val (f, d, b) = countTree(child)
            files += f
            dirs += d
            bytes += b
        }
        return Triple(files, dirs, bytes)
    }

    @Test
    fun fullyMulticoreScanner_noDroppedSubtreesAcrossIterations() {
        val tempRoot = Files.createTempDirectory("disky_p1_multi_").toFile()
        try {
            val (expectedFiles, expectedBytes) = createTree(tempRoot, depth = 4, dirsPerLevel = 3, filesPerDir = 15, fileSize = 64)
            repeat(10) { iter ->
                val leafCount = AtomicInteger(0)
                val leafBytes = AtomicLong(0L)
                val scanner = FullyMulticoreFsScanner(object : ScannerCallback {
                    override fun setMaxSize(totalSpace: Long) {}
                    override fun currentlyScanning(item: String) {}
                    override fun foundLeaf(size: Long) {
                        leafCount.incrementAndGet()
                        leafBytes.addAndGet(size)
                    }
                })
                val root = scanner.scan(tempRoot, "")
                val (actualFiles, _, actualBytes) = countTree(root)
                assertEquals("Iteration $iter: errorCount should be 0", 0, scanner.errorCount.get())
                assertEquals("Iteration $iter: file count mismatch", expectedFiles, actualFiles)
                assertEquals("Iteration $iter: byte sum mismatch", expectedBytes, actualBytes)
                assertEquals("Iteration $iter: callback leaf count mismatch", expectedFiles, leafCount.get())
                assertEquals("Iteration $iter: callback byte sum mismatch", expectedBytes, leafBytes.get())
                assertEquals("Iteration $iter: root calculated size mismatch", expectedBytes, root.getCalculatedSize(true))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun fsScanner_noDroppedSubtrees() {
        val tempRoot = Files.createTempDirectory("disky_p1_fs_").toFile()
        try {
            val (expectedFiles, expectedBytes) = createTree(tempRoot, depth = 3, dirsPerLevel = 3, filesPerDir = 10, fileSize = 32)
            val scanner = FsScanner(null)
            val root = scanner.scan(tempRoot, "")
            val (actualFiles, _, actualBytes) = countTree(root)
            assertEquals(0, scanner.errorCount.get())
            assertEquals(expectedFiles, actualFiles)
            assertEquals(expectedBytes, actualBytes)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun fullyMulticoreScanner_stopCancelsPromptly() {
        val tempRoot = Files.createTempDirectory("disky_p1_cancel_").toFile()
        try {
            createTree(tempRoot, depth = 5, dirsPerLevel = 3, filesPerDir = 10, fileSize = 16)
            val scanner = FullyMulticoreFsScanner(null)
            val stopper = Thread {
                Thread.sleep(15)
                scanner.stop()
            }
            stopper.start()
            val start = System.currentTimeMillis()
            scanner.scan(tempRoot, "")
            val elapsed = System.currentTimeMillis() - start
            stopper.join(1000)
            assertTrue("Scanner should be marked stopped", scanner.stopped)
            assertTrue("Executor should be shut down", scanner.executor.isShutdown)
            assertTrue("Cancellation took too long: ${elapsed}ms", elapsed < 2000)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
