package com.opensync.foldersync.sync

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.provider.StorageProvider
import com.opensync.foldersync.provider.UploadProgress
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SyncEngineSmbMetadataTest {

    @Test
    fun newerWinsRetainsDestinationWhenItsTimestampIsNewerThanSource() {
        val source = MemoryProvider(
            file = RemoteFile("photo.jpg", "photo.jpg", false, 4, 10_000),
            contents = "same".toByteArray()
        )
        val destination = MemoryProvider(
            file = RemoteFile("photo.jpg", "photo.jpg", false, 4, 30_000),
            contents = "old!".toByteArray()
        )

        runEngine(source, destination)

        assertEquals(emptyList<String>(), destination.uploadedPaths)
    }

    @Test
    fun mirrorDoesNotRepeatUploadForSmallTimestampRoundingDifference() {
        val source = MemoryProvider(
            file = RemoteFile("photo.jpg", "photo.jpg", false, 4, 10_000),
            contents = "same".toByteArray()
        )
        val destination = MemoryProvider(
            file = RemoteFile("photo.jpg", "photo.jpg", false, 4, 11_500)
        )

        runEngine(source, destination)

        assertEquals(emptyList<String>(), destination.uploadedPaths)
    }

    private fun runEngine(source: StorageProvider, destination: StorageProvider) {
        SyncEngine(
            source,
            destination,
            FolderPair(
                id = 1,
                name = "metadata-test",
                localFolder = "source",
                syncMode = SyncMode.LEGACY,
                direction = SyncDirection.TO_REMOTE,
                deleteOrphans = false
            ),
            File(System.getProperty("java.io.tmpdir") ?: ".")
        ).run(emptyList(), null)
    }

    private class MemoryProvider(
        private val file: RemoteFile,
        contents: ByteArray = ByteArray(0)
    ) : StorageProvider {
        val uploadedPaths = mutableListOf<String>()
        private var bytes = contents.copyOf()

        override fun connect() = Unit

        override fun listDir(relDir: String): List<RemoteFile> =
            if (relDir.isEmpty()) listOf(file) else emptyList()

        override fun stat(relPath: String): RemoteFile? = file.takeIf { it.relPath == relPath }
        override fun makeDir(relDir: String) = Unit
        override fun deleteFile(relPath: String) = Unit
        override fun deleteDir(relDir: String) = Unit
        override fun rename(fromRel: String, toRel: String) = Unit

        override fun download(relPath: String, dest: File) {
            dest.writeBytes(bytes)
        }

        override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
            uploadedPaths += relPath
            bytes = src.readBytes()
        }

        override fun close() = Unit
    }
}
