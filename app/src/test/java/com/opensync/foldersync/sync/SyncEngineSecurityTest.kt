package com.opensync.foldersync.sync

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncStateEntry
import com.opensync.foldersync.provider.LocalProvider
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.provider.StorageProvider
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SyncEngineSecurityTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun incompleteNestedScanAbortsBeforeOrphanDeletion() {
        val source = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("nested", "nested", true, 0, 0))),
            failingDirectory = "nested"
        )
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("orphan.txt", "orphan.txt", false, 1, 1)))
        )
        val result = runCatching {
            engine(source, destination, deleteOrphans = true).run(emptyList(), null)
        }

        assertTrue("A failed recursive listing must fail the sync", result.isFailure)
        assertTrue("A failed scan must not delete destination files", destination.deletedFiles.isEmpty())
    }

    @Test
    fun backupModeUploadsLocalFilesButNeverDeletesRemoteOrphans() {
        val source = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("new.txt", "new.txt", false, 3, 2_000)))
        )
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("remote-only.txt", "remote-only.txt", false, 5, 1_000)))
        )

        engine(source, destination, deleteOrphans = true, syncMode = SyncMode.BACKUP).run(emptyList(), null)

        assertTrue("Backup must upload local files", destination.uploadedPaths.contains("new.txt"))
        assertTrue("Backup must keep remote-only files", destination.deletedFiles.isEmpty())
    }

    @Test
    fun backupProgressReportsDetailedCopyAndVerifiedFileCount() {
        val source = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("report.txt", "report.txt", false, 3, 2_000)))
        )
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("archive-only.txt", "archive-only.txt", false, 4, 1_000)))
        )
        val entries = mutableListOf<String>()
        var filesCopied = 0
        var bytesCopied = 0L
        val progress = object : SyncEngine.Progress {
            override fun update(message: String, done: Int, total: Int) = Unit
            override fun log(message: String) { entries += message }
            override fun fileCopied(bytes: Long) {
                filesCopied++
                bytesCopied += bytes
            }
        }

        engine(source, destination, syncMode = SyncMode.BACKUP).run(emptyList(), progress)

        assertTrue(entries.any { it.contains("Scanning local source folder") })
        assertTrue(entries.any { it.contains("Copy started ↑ 'report.txt'") })
        assertTrue(entries.any { it.contains("Copy completed ↑ 'report.txt'") && it.contains("SHA-256 verified") })
        assertTrue(entries.any { it.contains("remote deletions are disabled") })
        assertTrue(entries.any { it.contains("Keeping 1 remote-only file(s)") })
        assertTrue(destination.deletedFiles.isEmpty())
        assertTrue("one completed file should update the durable counter", filesCopied == 1 && bytesCopied == 3L)
    }

    @Test
    fun twoWayModeTransfersChangesInBothDirections() {
        val local = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("phone.txt", "phone.txt", false, 3, 2_000)))
        )
        val remote = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("nas.txt", "nas.txt", false, 3, 2_000)))
        )

        engine(local, remote, syncMode = SyncMode.TWO_WAY).run(emptyList(), null)

        assertTrue("Two-way sync must upload local-only files", remote.uploadedPaths.contains("phone.txt"))
        assertTrue("Two-way sync must download remote-only files", remote.downloadedPaths.contains("nas.txt"))
    }

    @Test
    fun localFileNamesAreMadePortableBeforeUploading() {
        val root = temporaryFolder.newFolder("local-source")
        val original = File(root, "ä ö ü Ä Ö Ü ß æ ø å Æ Ø Å file.txt")
        original.writeText("content")
        val destination = MemoryProvider()

        engine(LocalProvider(root.absolutePath), destination).run(emptyList(), null)

        val renamed = File(root, "ae_oe_ue_Ae_Oe_Ue_ss_ae_oe_aa_Ae_Oe_Aa_file.txt")
        assertTrue("the Android-side file must be renamed", renamed.isFile)
        assertTrue("the original name must no longer exist", !original.exists())
        assertTrue("the renamed path must be uploaded", destination.uploadedPaths.contains(renamed.name))
        assertTrue("the file contents must be retained", destination.hasContent(renamed.name, "content".toByteArray()))
    }

    @Test
    fun portableNameCollisionSkipsOnlyAffectedFilesAndIsLogged() {
        val root = temporaryFolder.newFolder("local-collision")
        val original = File(root, "Müller.txt").apply { writeText("umlaut") }
        val existingTarget = File(root, "Mueller.txt").apply { writeText("existing") }
        File(root, "safe file.txt").writeText("safe")
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(
                RemoteFile("Müller.txt", "Müller.txt", false, 6, 1_000),
                RemoteFile("Mueller.txt", "Mueller.txt", false, 8, 1_000)
            ))
        )

        val result = engine(LocalProvider(root.absolutePath), destination, deleteOrphans = true)
            .run(emptyList(), null)

        assertTrue(original.isFile)
        assertTrue(existingTarget.isFile)
        assertTrue("non-colliding files should still be normalized and uploaded", destination.uploadedPaths.contains("safe_file.txt"))
        assertTrue("colliding files must not be uploaded", !destination.uploadedPaths.contains("Müller.txt") &&
            !destination.uploadedPaths.contains("Mueller.txt"))
        assertTrue("remote collision paths must not be deleted", destination.deletedFiles.isEmpty())
        assertTrue("the successful sync log message must identify the collision", result.message.contains("Müller.txt") &&
            result.message.contains("Mueller.txt"))
    }

    @Test
    fun portableCollisionInTwoWaySyncPreservesFilesAndPreviousState() {
        val root = temporaryFolder.newFolder("two-way-local-collision")
        val original = File(root, "Müller.txt").apply { writeText("umlaut") }
        val existingTarget = File(root, "Mueller.txt").apply { writeText("existing") }
        val remote = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("Mueller.txt", "Mueller.txt", false, 8, 1_000)))
        )
        val previousState = listOf(
            SyncStateEntry(
                pairId = 1,
                relPath = "Müller.txt",
                localSize = original.length(),
                localMtime = original.lastModified(),
                remoteSize = 0,
                remoteMtime = 0
            )
        )

        val result = engine(
            LocalProvider(root.absolutePath),
            remote,
            deleteOrphans = true,
            syncMode = SyncMode.TWO_WAY
        ).run(previousState, null)

        assertTrue("the collision sources must remain on the device", original.isFile && existingTarget.isFile)
        assertTrue("the colliding path must not be downloaded or uploaded", remote.uploadedPaths.isEmpty() &&
            remote.downloadedPaths.isEmpty())
        assertTrue("the previous baseline for a skipped path must be retained", result.newState == previousState)
    }

    @Test
    fun traversalInRemoteEntryIsRejectedDuringScan() {
        val source = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("../outside.txt", "../outside.txt", false, 1, 1)))
        )
        val destination = MemoryProvider()

        assertThrows(IOException::class.java) {
            engine(source, destination).run(emptyList(), null)
        }
        assertTrue(destination.uploadedPaths.isEmpty())
    }

    @Test
    fun localProviderRejectsPathsOutsideItsRoot() {
        val root = temporaryFolder.newFolder("sync-root")
        val outside = File(root.parentFile, "outside.txt")
        val provider = LocalProvider(root.absolutePath)

        assertThrows(IOException::class.java) {
            provider.fileFor("../${outside.name}")
        }
    }

    @Test
    fun localProviderRejectsSymlinkEscapes() {
        val root = temporaryFolder.newFolder("sync-root")
        val outside = temporaryFolder.newFolder("outside")
        Files.createSymbolicLink(File(root, "linked").toPath(), outside.toPath())

        assertThrows(IOException::class.java) {
            LocalProvider(root.absolutePath).fileFor("linked/secret.txt")
        }
    }

    private fun engine(
        source: StorageProvider,
        destination: StorageProvider,
        deleteOrphans: Boolean = false,
        syncMode: SyncMode = SyncMode.LEGACY
    ) = SyncEngine(
        source,
        destination,
        FolderPair(
            id = 1,
            name = "security-test",
            localFolder = "source",
            syncMode = syncMode,
            direction = SyncDirection.TO_REMOTE,
            deleteOrphans = deleteOrphans
        ),
        temporaryFolder.root
    )

    private class MemoryProvider(
        private val entries: Map<String, List<RemoteFile>> = emptyMap(),
        private val failingDirectory: String? = null
    ) : StorageProvider {
        val deletedFiles = mutableListOf<String>()
        val uploadedPaths = mutableListOf<String>()
        val downloadedPaths = mutableListOf<String>()
        private val contents = entries.values.flatten()
            .filterNot { it.isDirectory }
            .associate { it.relPath to ByteArray(it.size.toInt()) }
            .toMutableMap()

        fun hasContent(path: String, expected: ByteArray): Boolean = contents[path]?.contentEquals(expected) == true

        override fun connect() = Unit

        override fun listDir(relDir: String): List<RemoteFile> {
            if (relDir == failingDirectory) throw IOException("Listing failed")
            return entries[relDir].orEmpty()
        }

        override fun stat(relPath: String): RemoteFile? = null
        override fun makeDir(relDir: String) = Unit
        override fun deleteFile(relPath: String) { deletedFiles += relPath }
        override fun deleteDir(relDir: String) = Unit
        override fun rename(fromRel: String, toRel: String) = Unit
        override fun download(relPath: String, dest: File) {
            downloadedPaths += relPath
            dest.writeBytes(contents[relPath] ?: throw IOException("Missing test file: $relPath"))
        }
        override fun upload(
            src: File,
            relPath: String,
            mtime: Long,
            onProgress: com.opensync.foldersync.provider.UploadProgress?
        ) {
            uploadedPaths += relPath
            contents[relPath] = src.readBytes()
        }
        override fun close() = Unit
    }
}