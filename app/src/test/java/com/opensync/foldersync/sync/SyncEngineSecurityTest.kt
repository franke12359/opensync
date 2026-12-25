package com.opensync.foldersync.sync

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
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
    fun portableNameCollisionFailsWithoutRenamingOrUploadingFiles() {
        val root = temporaryFolder.newFolder("local-collision")
        val original = File(root, "Müller.txt").apply { writeText("umlaut") }
        val existingTarget = File(root, "Mueller.txt").apply { writeText("existing") }
        val destination = MemoryProvider()

        assertThrows(IOException::class.java) {
            engine(LocalProvider(root.absolutePath), destination).run(emptyList(), null)
        }

        assertTrue(original.isFile)
        assertTrue(existingTarget.isFile)
        assertTrue("no files should be uploaded after a collision", destination.uploadedPaths.isEmpty())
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