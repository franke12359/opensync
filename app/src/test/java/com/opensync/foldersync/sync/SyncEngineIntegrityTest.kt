package com.opensync.foldersync.sync

import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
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

    private fun engine(source: StorageProvider, destination: StorageProvider) = SyncEngine(
        source,
        destination,
        FolderPair(
            id = 1,
            name = "integrity-test",
            localFolder = "source",
            syncMode = SyncMode.LEGACY,
            direction = SyncDirection.TO_REMOTE
        ),
        File(System.getProperty("java.io.tmpdir") ?: ".")
    )

    private class MemoryProvider(
        initialContents: Map<String, ByteArray> = emptyMap(),
        private var corruptFirstUpload: Boolean = false,
        private val corruptEveryUpload: Boolean = false,
        private val modifiedTime: Long = 1_000L
    ) : StorageProvider {
        val contents = initialContents.toMutableMap()

        override fun connect() = Unit

        override fun listDir(relDir: String): List<RemoteFile> = if (relDir.isEmpty()) {
            contents.map { (path, data) ->
                RemoteFile(path, path, false, data.size.toLong(), modifiedTime)
            }
        } else {
            emptyList()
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

        override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
            val uploaded = src.readBytes()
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