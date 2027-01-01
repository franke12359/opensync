package com.opensync.foldersync.sync

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.SyncStateEntry
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.files.FileOps
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.provider.StorageProvider
import com.opensync.foldersync.provider.UploadProgress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class SyncEngineIntegrityTest {

    @Test
    fun syncFailsWhenUploadedContentHasSameSizeButDifferentSha256() {
        val previous = "old!".toByteArray()
        val sourceProvider = MemoryProvider(mapOf("photo.jpg" to "good".toByteArray()), modifiedTime = 10_000L)
        val destination = MemoryProvider(
            mapOf("photo.jpg" to previous),
            corruptFirstUpload = true
        )

        assertThrows(IOException::class.java) {
            engine(sourceProvider, destination).run(emptyList(), null)
        }
        assertArrayEquals("failed verification must restore the prior file", previous, destination.contents["photo.jpg"])
    }

    @Test
    fun successfulCopyKeepsTheOriginalBytes() {
        val bytes = "verified content".toByteArray()
        val source = MemoryProvider(mapOf("document.txt" to bytes))
        val destination = MemoryProvider()

        val result = engine(source, destination).run(emptyList(), null)

        assertArrayEquals(bytes, destination.contents["document.txt"])
        assertEquals(1, result.filesCopied)
        assertEquals(listOf("document.txt"), result.destinationSnapshot?.map { it.relPath })
        assertEquals(1_000L, result.destinationSnapshot?.single()?.modifiedTime)
    }

    @Test
    fun restoreCopiesRemoteFilesToAndroidAndKeepsAndroidOnlyFiles() {
        val remote = MemoryProvider(mapOf("from-backup.txt" to "restored".toByteArray()))
        val android = MemoryProvider(mapOf("android-only.txt" to "keep me".toByteArray()))
        val pair = FolderPair(
            id = 1,
            name = "restore-test",
            localFolder = "android",
            syncMode = SyncMode.RESTORE,
            direction = SyncDirection.FROM_REMOTE,
            deleteOrphans = true
        )

        val result = SyncEngine(
            local = android,
            remote = remote,
            pair = pair,
            tempDir = File(System.getProperty("java.io.tmpdir") ?: ".")
        ).run(emptyList(), null)

        assertEquals(setOf("from-backup.txt", "android-only.txt"), android.contents.keys)
        assertArrayEquals("restored".toByteArray(), android.contents["from-backup.txt"])
        assertEquals(setOf("from-backup.txt"), remote.contents.keys)
        assertEquals(1, result.filesCopied)
        assertTrue(result.newState.isEmpty())
        assertEquals(null, result.destinationSnapshot)
    }

    @Test
    fun restoreRemoteWinsConflictReplacesTheAndroidFile() {
        val remote = MemoryProvider(mapOf("shared.txt" to "remote version".toByteArray()), modifiedTime = 2_000L)
        val android = MemoryProvider(mapOf("shared.txt" to "local version".toByteArray()), modifiedTime = 1_000L)
        val pair = FolderPair(
            id = 1,
            name = "restore-remote-wins-test",
            localFolder = "android",
            syncMode = SyncMode.RESTORE,
            conflictRule = ConflictRule.REMOTE_WINS,
            versionExistingFiles = false
        )

        val result = SyncEngine(
            local = android,
            remote = remote,
            pair = pair,
            tempDir = File(System.getProperty("java.io.tmpdir") ?: ".")
        ).run(emptyList(), null)

        assertArrayEquals("remote version".toByteArray(), android.contents["shared.txt"])
        assertEquals(1, result.filesCopied)
        assertArrayEquals("remote version".toByteArray(), remote.contents["shared.txt"])
    }

    @Test
    fun restoreLocalWinsConflictKeepsTheAndroidFile() {
        val remote = MemoryProvider(mapOf("shared.txt" to "remote version".toByteArray()), modifiedTime = 2_000L)
        val android = MemoryProvider(mapOf("shared.txt" to "local version".toByteArray()), modifiedTime = 1_000L)
        val pair = FolderPair(
            id = 1,
            name = "restore-local-wins-test",
            localFolder = "android",
            syncMode = SyncMode.RESTORE,
            conflictRule = ConflictRule.LOCAL_WINS,
            versionExistingFiles = false
        )

        val result = SyncEngine(
            local = android,
            remote = remote,
            pair = pair,
            tempDir = File(System.getProperty("java.io.tmpdir") ?: ".")
        ).run(emptyList(), null)

        assertArrayEquals("local version".toByteArray(), android.contents["shared.txt"])
        assertEquals(0, result.filesCopied)
        assertArrayEquals("remote version".toByteArray(), remote.contents["shared.txt"])
    }

    @Test
    fun ignoresDotPrefixedFilesAndFoldersWhenConfigured() {
        val source = MemoryProvider(
            mapOf(
                "visible.txt" to byteArrayOf(1),
                ".hidden.txt" to byteArrayOf(2),
                ".cache/inside.txt" to byteArrayOf(3)
            )
        )
        val destination = MemoryProvider()
        val pair = FolderPair(
            id = 1,
            name = "dot-file-test",
            localFolder = "source",
            syncMode = SyncMode.BACKUP,
            ignoreDotFiles = true
        )

        val result = engine(source, destination, pair).run(emptyList(), null)

        assertEquals(setOf("visible.txt"), destination.contents.keys)
        assertEquals(1, result.filesCopied)
    }

    @Test
    fun appliesDirectoryWhitelistAndBlacklistDuringSync() {
        val source = MemoryProvider(
            mapOf(
                "Photos/photo.jpg" to byteArrayOf(1),
                "Photos/cache/temporary.txt" to byteArrayOf(2),
                "Documents/readme.txt" to byteArrayOf(3)
            )
        )
        val destination = MemoryProvider()
        val pair = FolderPair(
            id = 1,
            name = "directory-filter-test",
            localFolder = "source",
            syncMode = SyncMode.BACKUP,
            includeSubfolders = true,
            includeFilter = "Photos/",
            excludeFilter = "cache/"
        )

        val result = engine(source, destination, pair).run(emptyList(), null)

        assertEquals(setOf("Photos/photo.jpg"), destination.contents.keys)
        assertEquals(1, result.filesCopied)
    }

    @Test
    fun ignoredDotFilesFromPreviousStateAreNotDeleted() {
        val source = MemoryProvider()
        val destination = MemoryProvider(mapOf(".hidden.txt" to byteArrayOf(1)))
        val pair = FolderPair(
            id = 1,
            name = "dot-file-state-test",
            localFolder = "source",
            syncMode = SyncMode.TWO_WAY,
            deleteOrphans = true,
            ignoreDotFiles = true
        )
        val previous = SyncStateEntry(1, ".hidden.txt", 1, 1_000L, 1, 1_000L)

        val result = engine(source, destination, pair).run(listOf(previous), null)

        assertTrue(destination.contents.containsKey(".hidden.txt"))
        assertEquals(0, result.filesDeleted)
    }

    @Test
    fun countsFilesRecursivelyWithoutCountingDirectories() {
        val provider = MemoryProvider(
            mapOf(
                "parent/first.txt" to byteArrayOf(1),
                "parent/nested/second.txt" to byteArrayOf(2),
                "parent/nested/third.txt" to byteArrayOf(3),
                "outside.txt" to byteArrayOf(4)
            )
        )

        assertEquals(3L, FileOps.countFilesTree(provider, "parent"))
    }

    @Test
    fun cachedDestinationMetadataAvoidsASecondDestinationScan() {
        val bytes = "already copied".toByteArray()
        val source = MemoryProvider(mapOf("document.txt" to bytes))
        val destination = MemoryProvider(mapOf("document.txt" to bytes))
        val pair = FolderPair(name = "backup-cache", localFolder = "source", syncMode = SyncMode.BACKUP)

        val result = SyncEngine(
            source,
            destination,
            pair,
            File(System.getProperty("java.io.tmpdir") ?: ".")
        ).run(
            prevState = emptyList(),
            progress = null,
            cachedDestination = listOf(RemoteFile("document.txt", "document.txt", false, bytes.size.toLong(), 1_000L))
        )

        assertEquals(1, source.listDirCalls)
        assertEquals(0, destination.listDirCalls)
        assertEquals(1, result.filesChecked)
        assertEquals(0, result.filesCopied)
        assertEquals("document.txt", result.destinationSnapshot?.single()?.relPath)
    }

    @Test
    fun recordsFilesScannedAcrossBothFolders() {
        val source = MemoryProvider(mapOf("local-a.txt" to byteArrayOf(1), "local-b.txt" to byteArrayOf(2)))
        val destination = MemoryProvider(mapOf("remote.txt" to byteArrayOf(3)))
        val scannedCounts = mutableListOf<Int>()
        val progress = object : SyncEngine.Progress {
            override fun update(message: String, done: Int, total: Int) = Unit

            override fun filesScanned(count: Int) {
                scannedCounts += count
            }
        }

        val result = engine(source, destination).run(emptyList(), progress)

        assertEquals(3, result.filesChecked)
        assertEquals(listOf(3), scannedCounts)
    }

    @Test
    fun reportsProgressForTheCurrentFileSeparatelyFromTheFileCount() {
        val source = MemoryProvider(mapOf("document.txt" to ByteArray(100) { it.toByte() }))
        val destination = MemoryProvider()
        val fileProgress = ArrayList<Int>()
        val progress = object : SyncEngine.Progress {
            override fun update(message: String, done: Int, total: Int) = Unit

            override fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
                assertEquals(0, done)
                assertEquals(1, total)
                fileProgress += filePercent
            }
        }

        engine(source, destination).run(emptyList(), progress)

        assertTrue("current file should report intermediate progress", fileProgress.any { it in 1..99 })
        assertEquals(100, fileProgress.last())
    }

    @Test
    fun progressCountsCompletedFilesAndKeepsTheCurrentTransferPending() {
        val source = MemoryProvider(
            linkedMapOf(
                "unchanged.txt" to "same".toByteArray(),
                "copy.txt" to "new content".toByteArray()
            )
        )
        val destination = MemoryProvider(mapOf("unchanged.txt" to "same".toByteArray()))
        val updates = mutableListOf<Triple<String, Int, Int>>()
        val currentFileUpdates = mutableListOf<Triple<String, Int, Int>>()
        val progress = object : SyncEngine.Progress {
            override fun update(message: String, done: Int, total: Int) {
                updates += Triple(message, done, total)
            }

            override fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
                currentFileUpdates += Triple(message, done, total)
            }
        }

        engine(source, destination).run(emptyList(), progress)

        assertTrue(updates.contains(Triple("", 1, 2)))
        assertTrue(currentFileUpdates.any { (message, done, total) ->
            message == "↑ copy.txt → copy.txt" && done == 1 && total == 2
        })
        assertTrue(updates.contains(Triple("", 2, 2)))
    }

    @Test
    fun oneWayTransferPlanCopiesMostPopulatedDirectoriesFirst() {
        val source = MemoryProvider(
            linkedMapOf(
                "quiet/first.txt" to byteArrayOf(1),
                "busy/large.txt" to ByteArray(9) { it.toByte() },
                "busy/small.txt" to byteArrayOf(1),
                "busy/middle.txt" to ByteArray(5) { it.toByte() }
            )
        )
        val destination = MemoryProvider()
        val transferOrder = mutableListOf<String>()
        val progress = object : SyncEngine.Progress {
            override fun update(message: String, done: Int, total: Int) = Unit

            override fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
                if (transferOrder.lastOrNull() != message) transferOrder += message
            }
        }

        engine(source, destination).run(emptyList(), progress)

        assertEquals(
            listOf(
                "↑ small.txt → small.txt",
                "↑ middle.txt → middle.txt",
                "↑ large.txt → large.txt",
                "↑ first.txt → first.txt"
            ),
            transferOrder
        )
    }

    @Test
    fun twoWayTransferPlanCopiesMostPopulatedDestinationDirectoryFirst() {
        val local = MemoryProvider(
            mapOf(
                "busy/large-local.txt" to ByteArray(9) { it.toByte() },
                "busy/small-local.txt" to byteArrayOf(1),
                "busy/middle-local.txt" to ByteArray(5) { it.toByte() }
            )
        )
        val remote = MemoryProvider(mapOf("quiet/small-remote.txt" to byteArrayOf(1)))
        val transferOrder = mutableListOf<String>()
        val progress = object : SyncEngine.Progress {
            override fun update(message: String, done: Int, total: Int) = Unit

            override fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
                if (transferOrder.lastOrNull() != message) transferOrder += message
            }
        }
        val sync = SyncEngine(
            local,
            remote,
            FolderPair(id = 1, name = "two-way-size-test", localFolder = "source", syncMode = SyncMode.TWO_WAY),
            File(System.getProperty("java.io.tmpdir") ?: ".")
        )

        sync.run(emptyList(), progress)

        assertEquals(
            listOf(
                "↑ small-local.txt → small-local.txt",
                "↑ middle-local.txt → middle-local.txt",
                "↑ large-local.txt → large-local.txt",
                "↓ small-remote.txt → small-remote.txt"
            ),
            transferOrder
        )
    }

    @Test
    fun skippedTwoWayConflictRemainsCountedAsUnsynchronized() {
        val source = MemoryProvider(mapOf("conflict.txt" to "local".toByteArray()))
        val destination = MemoryProvider(mapOf("conflict.txt" to "remote".toByteArray()))
        val updates = mutableListOf<Pair<Int, Int>>()
        val progress = SyncEngine.Progress { _, done, total -> updates += done to total }
        val pair = FolderPair(
            id = 1,
            name = "conflict-test",
            localFolder = "source",
            syncMode = SyncMode.TWO_WAY,
            conflictRule = ConflictRule.SKIP
        )
        val sync = SyncEngine(
            source,
            destination,
            pair,
            File(System.getProperty("java.io.tmpdir") ?: ".")
        )

        sync.run(emptyList(), progress)

        assertTrue(updates.isNotEmpty())
        assertTrue(updates.all { (done, total) -> done == 0 && total == 1 })
    }

    @Test
    fun failedRestoreIsReportedAlongWithTheIntegrityFailure() {
        val source = MemoryProvider(mapOf("photo.jpg" to "good".toByteArray()), modifiedTime = 10_000L)
        val destination = MemoryProvider(
            mapOf("photo.jpg" to "old!".toByteArray()),
            corruptEveryUpload = true
        )

        val failure = assertThrows(IOException::class.java) {
            engine(source, destination).run(emptyList(), null)
        }

        assertTrue(failure.message.orEmpty().contains("restoring the previous destination also failed"))
    }

    private fun engine(
        source: StorageProvider,
        destination: StorageProvider,
        pair: FolderPair = FolderPair(
            id = 1,
            name = "integrity-test",
            localFolder = "source",
            syncMode = SyncMode.LEGACY,
            direction = SyncDirection.TO_REMOTE
        )
    ) = SyncEngine(
        source,
        destination,
        pair,
        File(System.getProperty("java.io.tmpdir") ?: ".")
    )

    private class MemoryProvider(
        initialContents: Map<String, ByteArray> = emptyMap(),
        private var corruptFirstUpload: Boolean = false,
        private val corruptEveryUpload: Boolean = false,
        private val modifiedTime: Long = 1_000L
    ) : StorageProvider {
        val contents = initialContents.toMutableMap()
        var listDirCalls = 0
            private set

        override fun connect() = Unit

        override fun listDir(relDir: String): List<RemoteFile> {
            listDirCalls++
            val prefix = if (relDir.isEmpty()) "" else "$relDir/"
            val children = LinkedHashMap<String, RemoteFile>()
            contents.forEach { (path, data) ->
                if (!path.startsWith(prefix)) return@forEach
                val remainder = path.removePrefix(prefix)
                if (remainder.isEmpty()) return@forEach
                val name = remainder.substringBefore('/')
                val childPath = if (relDir.isEmpty()) name else "$relDir/$name"
                val isDirectory = remainder.contains('/')
                children[childPath] = RemoteFile(
                    childPath,
                    name,
                    isDirectory,
                    if (isDirectory) 0L else data.size.toLong(),
                    modifiedTime
                )
            }
            return children.values.toList()
        }

        override fun stat(relPath: String): RemoteFile? = contents[relPath]?.let { data ->
            RemoteFile(relPath, relPath, false, data.size.toLong(), modifiedTime)
        }

        override fun makeDir(relDir: String) = Unit
        override fun deleteFile(relPath: String) { contents.remove(relPath) }
        override fun deleteDir(relDir: String) = Unit
        override fun rename(fromRel: String, toRel: String) {
            contents.remove(fromRel)?.let { contents[toRel] = it }
        }

        override fun download(relPath: String, dest: File) {
            val data = contents[relPath] ?: throw IOException("Missing test file: $relPath")
            dest.writeBytes(data)
        }

        override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
            download(relPath, dest)
            val size = dest.length()
            onProgress?.invoke(size / 2)
            onProgress?.invoke(size)
        }

        override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
            val uploaded = src.readBytes()
            onProgress?.invoke(uploaded.size / 2L)
            onProgress?.invoke(uploaded.size.toLong())
            contents[relPath] = if ((corruptFirstUpload || corruptEveryUpload) && uploaded.isNotEmpty()) {
                corruptFirstUpload = false
                uploaded.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            } else {
                uploaded
            }
        }

        override fun close() = Unit
    }
}