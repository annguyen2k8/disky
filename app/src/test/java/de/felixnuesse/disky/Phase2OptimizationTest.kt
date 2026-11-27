package de.felixnuesse.disky

import de.felixnuesse.disky.model.StorageBranch
import de.felixnuesse.disky.model.StorageLeaf
import de.felixnuesse.disky.model.StorageType
import de.felixnuesse.disky.scanner.FullyMulticoreFsScanner
import de.felixnuesse.disky.scanner.ScanConfig
import de.felixnuesse.disky.scanner.ScannerCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Phase2OptimizationTest {

    @Test
    fun symlinkLoop_isSkippedWhenFollowSymlinksDisabled() {
        val tempRoot = Files.createTempDirectory("disky_p2_symlink_").toFile()
        try {
            val sub = File(tempRoot, "sub").apply { mkdirs() }
            File(sub, "a.bin").writeBytes(ByteArray(100))
            val link = File(sub, "loop_to_root").toPath()
            Files.createSymbolicLink(link, tempRoot.toPath())

            val scanner = FullyMulticoreFsScanner(null, ScanConfig(followSymlinks = false))
            val root = scanner.scan(tempRoot, "")
            assertEquals(100L, root.getCalculatedSize(true))
            assertEquals(1L, scanner.scannedFiles.get())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun mergePartialTree_invalidatesAncestorsCorrectly() {
        val root = StorageBranch("/root", StorageType.FOLDER)
        val mid = StorageBranch("mid", StorageType.FOLDER)
        val leafDir = StorageBranch("leafDir", StorageType.FOLDER)
        leafDir.addChildren(StorageLeaf("old.bin", StorageType.FILE, 500L))
        mid.addChildren(leafDir)
        root.addChildren(mid)

        assertEquals(500L, root.getCalculatedSize(false))

        val partialRoot = StorageBranch("/root/mid/leafDir", StorageType.FOLDER)
        partialRoot.addChildren(StorageLeaf("new.bin", StorageType.FILE, 1200L))

        assertTrue(root.mergePartialTree(partialRoot))
        assertEquals(1200L, root.getCalculatedSize(false))
    }

    @Test
    fun batchedProgressAndLazyUri_reducesCallbacksAndAllocations() {
        val tempRoot = Files.createTempDirectory("disky_p2_batch_").toFile()
        try {
            val dir = File(tempRoot, "batch_dir").apply { mkdirs() }
            for (i in 0 until 50) {
                File(dir, "f_$i.txt").writeBytes(ByteArray(10))
            }
            val callbackCalls = AtomicInteger(0)
            val callbackBytes = AtomicLong(0L)
            val scanner = FullyMulticoreFsScanner(object : ScannerCallback {
                override fun setMaxSize(totalSpace: Long) {}
                override fun currentlyScanning(item: String) {}
                override fun foundLeaf(size: Long) {
                    callbackCalls.incrementAndGet()
                    callbackBytes.addAndGet(size)
                }
            })
            val root = scanner.scan(tempRoot, "")
            assertEquals(500L, root.getCalculatedSize(true))
            assertEquals(500L, callbackBytes.get())
            assertTrue("Expected batched callbacks (< 50), got ${callbackCalls.get()}", callbackCalls.get() <= 2)

            val firstDir = root.getChildren().first { it.name == "batch_dir" }
            val firstFile = firstDir.getChildren().first()
            assertEquals("", firstFile.uri)
            assertEquals(0L, firstFile.scanDate)
            assertTrue(File(firstFile.getParentPath()).exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
