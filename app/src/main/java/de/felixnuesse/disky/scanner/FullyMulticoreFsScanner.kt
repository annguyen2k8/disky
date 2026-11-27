package de.felixnuesse.disky.scanner

import de.felixnuesse.disky.extensions.tag
import de.felixnuesse.disky.model.StorageBranch
import de.felixnuesse.disky.model.StorageLeaf
import de.felixnuesse.disky.model.StoragePrototype
import de.felixnuesse.disky.model.StorageType
import timber.log.Timber
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong


class FullyMulticoreFsScanner(
    var callback: ScannerCallback?,
    private val config: ScanConfig = ScanConfig()
) : ScannerInterface {

    constructor(callback: ScannerCallback?) : this(callback, ScanConfig())

    @Volatile
    var stopped = false

    var cores = config.fsConcurrency.coerceAtLeast(1)

    val executor: ExecutorService = Executors.newWorkStealingPool(cores)
    var lastScan = 0L

    private val activeTasks = AtomicInteger(0)
    private val completionLatch = CountDownLatch(1)
    private val visitedDirIds: MutableSet<Any>? = if (config.followSymlinks) ConcurrentHashMap.newKeySet() else null
    val errorCount = AtomicInteger(0)
    val scannedFiles = AtomicLong(0L)
    val scannedDirs = AtomicLong(0L)
    val skippedCycles = AtomicLong(0L)

    fun submit(task: StoragePrototype, directory: Path) {
        if (stopped) return
        activeTasks.incrementAndGet()
        try {
            executor.submit {
                try {
                    if (!stopped) {
                        scanFolder(task, directory)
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

    private fun markDirectoryVisited(directory: Path, attrs: BasicFileAttributes?): Boolean {
        val visited = visitedDirIds ?: return true
        val resolvedAttrs = attrs ?: try {
            Files.readAttributes(directory, BasicFileAttributes::class.java)
        } catch (_: Exception) {
            null
        }
        val identity = resolveDirectoryIdentity(directory, resolvedAttrs)
        val isNew = visited.add(identity)
        if (!isNew) {
            skippedCycles.incrementAndGet()
        }
        return isNew
    }

    private fun resolveDirectoryIdentity(directory: Path, attrs: BasicFileAttributes?): Any {
        val key = attrs?.fileKey()
        if (key != null) {
            return key
        }
        return try {
            directory.toRealPath().toString()
        } catch (_: Exception) {
            directory.toAbsolutePath().normalize().toString()
        }
    }

    private fun internalFullyMultithreadedScan(file: File, subfolder: String): StoragePrototype {
        val rootFolder = getFullPath(file, subfolder)
        val root = StorageBranch(rootFolder)
        val rootPath = File(rootFolder).toPath()

        try {
            if (markDirectoryVisited(rootPath, null)) {
                submit(root, rootPath)
            }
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

    private fun scanFolder(folder: StoragePrototype, directory: Path): StoragePrototype {
        if (stopped) {
            return folder
        }
        scannedDirs.incrementAndGet()
        callback?.currentlyScanning(directory.toString())

        var dirBytes = 0L
        var dirFiles = 0L
        val linkOptions = if (config.followSymlinks) {
            emptyArray()
        } else {
            arrayOf(LinkOption.NOFOLLOW_LINKS)
        }

        try {
            Files.newDirectoryStream(directory).use { stream ->
                for (entry in stream) {
                    if (stopped) {
                        break
                    }
                    try {
                        val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, *linkOptions)
                        if (attrs.isSymbolicLink && !config.followSymlinks) {
                            continue
                        }
                        val name = entry.fileName?.toString() ?: continue
                        if (attrs.isRegularFile) {
                            val size = attrs.size()
                            val fe = StorageLeaf(name, StorageType.FILE, size)
                            fe.parent = folder
                            folder.addChildren(fe)
                            dirBytes += size
                            dirFiles++
                        } else if (attrs.isDirectory) {
                            if (!markDirectoryVisited(entry, attrs)) {
                                continue
                            }
                            val branch = StorageBranch(name, StorageType.FOLDER)
                            branch.parent = folder
                            folder.addChildren(branch)
                            submit(branch, entry)
                        }
                    } catch (_: Exception) {
                        errorCount.incrementAndGet()
                    }
                }
            }
        } catch (_: Exception) {
            errorCount.incrementAndGet()
        }

        if (dirFiles > 0) {
            scannedFiles.addAndGet(dirFiles)
        }
        if (dirBytes > 0) {
            callback?.foundLeaf(dirBytes)
        }
        return folder
    }
}
