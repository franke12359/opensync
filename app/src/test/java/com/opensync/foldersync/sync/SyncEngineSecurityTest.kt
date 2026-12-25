package com.opensync.foldersync.sync

import com.opensync.foldersync.data.FolderPair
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
        deleteOrphans: Boolean = false
    ) = SyncEngine(
        source,
        destination,
        FolderPair(
            id = 1,
            name = "security-test",
            localFolder = "source",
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
        override fun download(relPath: String, dest: File) = Unit
        override fun upload(
            src: File,
            relPath: String,
            mtime: Long,
            onProgress: com.opensync.foldersync.provider.UploadProgress?
        ) {
            uploadedPaths += relPath
        }
        override fun close() = Unit
    }
}