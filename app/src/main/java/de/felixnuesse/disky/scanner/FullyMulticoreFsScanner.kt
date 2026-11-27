package de.felixnuesse.disky.scanner

import de.felixnuesse.disky.extensions.tag
import de.felixnuesse.disky.model.StorageBranch
import de.felixnuesse.disky.model.StorageLeaf
import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageType
import timber.log.Timber
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger


class FullyMulticoreFsScanner(var callback: ScannerCallback?) : ScannerInterface {

    @Volatile
    var stopped = false

    var cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    val executor: ExecutorService = Executors.newWorkStealingPool(cores)
    var lastScan = 0L

    private val activeTasks = AtomicInteger(0)
    private val completionLatch = CountDownLatch(1)
    val errorCount = AtomicInteger(0)

    fun submit(task: StoragePrototype) {
        if (stopped) return
        activeTasks.incrementAndGet()
        try {
            executor.submit {
                try {
                    if (!stopped) {
                        scanFolder(task)
                    }
                } catch (t: Throwable) {
                    errorCount.incrementAndGet()
                    Timber.tag(tag()).e(t, "Error scanning folder: ${task.name}")
                } finally {
                    if (activeTasks.decrementAndGet() == 0) {
                        completionLatch.countDown()
                    }
                }
            }
        } catch (t: Throwable) {
            errorCount.incrementAndGet()
            if (activeTasks.decrementAndGet() == 0) {
                completionLatch.countDown()
            }
        }
    }

    override fun scan(file: File, subfolder: String): StoragePrototype {
        val start = System.currentTimeMillis()
        val result = internalFullyMultithreadedScan(file, subfolder)
        lastScan = System.currentTimeMillis() - start
        Timber.tag(tag()).e("Time: $lastScan ms (Fully Multi-Core;$cores)")
        return result
    }

    override fun stop() {
        stopped = true
        completionLatch.countDown()
        executor.shutdownNow()
    }

    private fun getFullPath(file: File, subfolder: String): String {
        return if (subfolder.isEmpty()) {
            file.absolutePath
        } else if (file.absolutePath.endsWith("/")) {
            file.absolutePath + subfolder
        } else {
            file.absolutePath + "/" + subfolder
        }
    }

    private fun internalFullyMultithreadedScan(file: File, subfolder: String): StoragePrototype {
        val rootFolder = getFullPath(file, subfolder)
        val root = StorageBranch(rootFolder)

        try {
            submit(root)
            if (activeTasks.get() == 0) {
                completionLatch.countDown()
            }
            completionLatch.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            executor.shutdown()
        }
        return root
    }

    private fun scanFolder(folder: StoragePrototype): StoragePrototype {
        if (stopped) {
            return folder
        }
        val directory = File(folder.getParentPath())

        callback?.currentlyScanning(directory.absolutePath)
        val entries = directory.listFiles() ?: return folder
        for (it in entries) {
            if (stopped) {
                return folder
            }
            if (it.isFile) {
                val fe = StorageLeaf(it.name, StorageType.FILE, it.length())
                fe.uri = it.toURI().toString()
                fe.parent = folder
                folder.addChildren(fe)
                callback?.foundLeaf(fe.getCalculatedSize())
            } else if (it.isDirectory) {
                val storageElementEntry = StorageBranch(it.name, StorageType.FOLDER)
                storageElementEntry.parent = folder
                folder.addChildren(storageElementEntry)
                submit(storageElementEntry)
            }
        }
        return folder
    }
}
