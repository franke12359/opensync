package com.opensync.foldersync.sync

import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncStateEntry
import com.opensync.foldersync.provider.LocalProvider
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.provider.StorageProvider
import com.opensync.foldersync.util.PathUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    fun localFileNamesArePortableOnlyAtTheDestination() {
        val root = temporaryFolder.newFolder("local-source")
        val original = File(root, "ä ö ü Ä Ö Ü ß æ ø å Æ Ø Å file.txt")
        original.writeText("content")
        val destination = MemoryProvider()

        engine(LocalProvider(root.absolutePath), destination).run(emptyList(), null)

        val portableName = PathUtil.portableFileName(original.name)
        assertTrue("the source file must keep its original name", original.isFile)
        assertTrue(portableName.matches(Regex("ae_oe_ue_Ae_Oe_Ue_ss_ae_oe_aa_Ae_Oe_Aa_file~[0-9a-f]{16}\\.txt")))
        assertTrue("the portable path must be uploaded", destination.uploadedPaths.contains(portableName))
        assertTrue("the file contents must be retained", destination.hasContent(portableName, "content".toByteArray()))
    }

    @Test
    fun existingPortableDestinationIsVersionedBeforeUpload() {
        val root = temporaryFolder.newFolder("local-versioned-source")
        val original = File(root, "Müller.txt").apply { writeText("new content") }
        original.setLastModified(2_000L)
        val portableName = PathUtil.portableFileName(original.name)
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile(portableName, portableName, false, 8, 1_000)))
        )

        engine(LocalProvider(root.absolutePath), destination, syncMode = SyncMode.BACKUP).run(emptyList(), null)

        val (originalTarget, versionedTarget) = destination.renamedPaths.single()
        assertEquals(portableName, originalTarget)
        val targetDate = SimpleDateFormat("yyyy-MM-dd_HH.mm.ss", Locale.US).format(Date(1_000L))
        assertEquals("${portableName.removeSuffix(".txt")} ($targetDate).txt", versionedTarget)
        assertTrue(destination.hasContent(versionedTarget, ByteArray(8)))
        assertTrue(destination.hasContent(portableName, "new content".toByteArray()))
        assertTrue("the local source must remain unchanged", original.isFile)
        assertEquals(1, destination.uploadedPaths.count { it == portableName })

        engine(LocalProvider(root.absolutePath), destination, syncMode = SyncMode.BACKUP).run(emptyList(), null)

        assertEquals("an unchanged second run must not create another version", 1, destination.renamedPaths.size)
        assertEquals("an unchanged second run must not re-upload", 1, destination.uploadedPaths.count { it == portableName })
    }

    @Test
    fun disablingDestinationVersioningOverwritesTheExistingFile() {
        val root = temporaryFolder.newFolder("local-versioning-disabled-source")
        val source = File(root, "Müller.txt").apply {
            writeText("new content")
            setLastModified(2_000L)
        }
        val portableName = PathUtil.portableFileName(source.name)
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile(portableName, portableName, false, 8, 1_000)))
        )

        engine(
            LocalProvider(root.absolutePath), destination,
            syncMode = SyncMode.BACKUP, versionExistingFiles = false
        ).run(emptyList(), null)

        assertTrue("disabling versioning should not rename the previous destination", destination.renamedPaths.isEmpty())
        assertTrue(destination.hasContent(portableName, "new content".toByteArray()))
        assertTrue("the source keeps its original name", source.isFile)
    }

    @Test
    fun portableDestinationVersionIsNotDeletedAsAnOrphan() {
        val root = temporaryFolder.newFolder("local-versioned-orphan-source")
        val source = File(root, "Müller.txt").apply {
            writeText("new content")
            setLastModified(2_000L)
        }
        val portableName = PathUtil.portableFileName(source.name)
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile(portableName, portableName, false, 8, 1_000)))
        )

        engine(LocalProvider(root.absolutePath), destination, deleteOrphans = true).run(emptyList(), null)

        val (_, versionedTarget) = destination.renamedPaths.single()
        assertTrue("the old destination version must be retained", destination.hasContent(versionedTarget, ByteArray(8)))
        assertTrue("the destination now contains the uploaded file", destination.hasContent(portableName, "new content".toByteArray()))
        assertTrue("versioned files are not orphans to delete", destination.deletedFiles.isEmpty())
    }

    @Test
    fun newerWinsOverwritesAnOlderDestinationWithoutCreatingBackupVersion() {
        val root = temporaryFolder.newFolder("local-newer-source")
        File(root, "report.txt").apply {
            writeText("new")
            setLastModified(20_000L)
        }
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("report.txt", "report.txt", false, 3, 10_000)))
        )

        engine(LocalProvider(root.absolutePath), destination).run(emptyList(), null)

        assertEquals(listOf("report.txt"), destination.uploadedPaths)
        assertTrue(destination.renamedPaths.isEmpty())
        assertTrue(destination.hasContent("report.txt", "new".toByteArray()))
    }

    @Test
    fun newerWinsKeepsANewerDestinationFile() {
        val root = temporaryFolder.newFolder("local-older-source")
        File(root, "report.txt").apply {
            writeText("old")
            setLastModified(10_000L)
        }
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("report.txt", "report.txt", false, 3, 20_000)))
        )

        engine(LocalProvider(root.absolutePath), destination).run(emptyList(), null)

        assertTrue("Newer Wins must retain the newer destination", destination.uploadedPaths.isEmpty())
        assertTrue(destination.hasContent("report.txt", ByteArray(3)))
    }

    @Test
    fun localWinsOverwritesANewerDestinationFile() {
        val root = temporaryFolder.newFolder("local-wins-source")
        File(root, "report.txt").apply {
            writeText("local")
            setLastModified(10_000L)
        }
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("report.txt", "report.txt", false, 3, 20_000)))
        )

        engine(LocalProvider(root.absolutePath), destination, conflictRule = ConflictRule.LOCAL_WINS)
            .run(emptyList(), null)

        assertEquals(listOf("report.txt"), destination.uploadedPaths)
        assertTrue(destination.hasContent("report.txt", "local".toByteArray()))
    }

    @Test
    fun sourceNameHashesKeepPortableTargetsDistinct() {
        val root = temporaryFolder.newFolder("local-collision")
        val original = File(root, "Müller.txt").apply { writeText("umlaut") }
        val samePortableName = File(root, "Mueller.txt").apply { writeText("existing") }
        File(root, "safe file.txt").writeText("safe")
        val destination = MemoryProvider()

        val result = engine(LocalProvider(root.absolutePath), destination, deleteOrphans = true)
            .run(emptyList(), null)
        val portableName = PathUtil.portableFileName(original.name)
        val safeName = PathUtil.portableFileName("safe file.txt")

        assertTrue(original.isFile)
        assertTrue(samePortableName.isFile)
        assertTrue("the transliterated name should include its source hash", portableName.matches(Regex("Mueller~[0-9a-f]{16}\\.txt")))
        assertTrue("both targets should be uploaded without a collision", destination.uploadedPaths.contains(portableName) &&
            destination.uploadedPaths.contains("Mueller.txt"))
        assertTrue("a filename changed only for whitespace should also include its hash", safeName.matches(Regex("safe_file~[0-9a-f]{16}\\.txt")))
        assertTrue(destination.uploadedPaths.contains(safeName))
        assertTrue("remote collision paths must not be deleted", destination.deletedFiles.isEmpty())
        assertTrue("distinct hashed names should not be reported as a collision", !result.message.contains("portable filename collision"))
    }

    @Test
    fun twoWaySyncKeepsOriginalNamesAndDoesNotDownloadASecondPortableCopy() {
        val root = temporaryFolder.newFolder("two-way-local-names")
        val original = File(root, "Müller.txt").apply {
            writeText("umlaut")
            setLastModified(2_000L)
        }
        val remote = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("Müller.txt", "Müller.txt", false, 6, 2_000)))
        )
        val provider = LocalProvider(root.absolutePath)

        val firstRun = engine(provider, remote, syncMode = SyncMode.TWO_WAY).run(emptyList(), null)
        val downloadsAfterFirstRun = remote.downloadedPaths.size
        val secondRun = engine(provider, remote, syncMode = SyncMode.TWO_WAY).run(firstRun.newState, null)

        assertTrue("the local source keeps its original name", original.isFile)
        assertTrue("the matching remote file needs no duplicate upload", remote.uploadedPaths.isEmpty())
        assertTrue("two-way sync does not create an alternate local filename", !File(root, "Mueller.txt").exists())
        assertEquals("a matching target is not downloaded again as a duplicate", downloadsAfterFirstRun, remote.downloadedPaths.size)
        assertTrue(secondRun.newState.any { it.relPath == "Müller.txt" })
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
    fun localProviderRenameDoesNotOverwriteAnExistingTarget() {
        val root = temporaryFolder.newFolder("rename-no-overwrite")
        val source = File(root, "source.txt").apply { writeText("source") }
        val target = File(root, "target.txt").apply { writeText("target") }

        assertThrows(IOException::class.java) {
            LocalProvider(root.absolutePath).rename("source.txt", "target.txt")
        }

        assertEquals("source", source.readText())
        assertEquals("target", target.readText())
    }

    @Test
    fun orphanDeletionPreservesFilesDifferingOnlyInCase() {
        val root = temporaryFolder.newFolder("case-orphan-source")
        File(root, "photo.jpg").apply { writeText("data") }
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("PHOTO.JPG", "PHOTO.JPG", false, 4, 1_000)))
        )

        engine(LocalProvider(root.absolutePath), destination, deleteOrphans = true).run(emptyList(), null)

        assertTrue("Case-differing destination files must not be deleted as orphans", destination.deletedFiles.isEmpty())
    }

    @Test
    fun versioningHandlesZeroModificationTimeWithoutCrashing() {
        val root = temporaryFolder.newFolder("zero-mtime-source")
        File(root, "file.txt").apply { writeText("new content") }
        val destination = MemoryProvider(
            entries = mapOf("" to listOf(RemoteFile("file.txt", "file.txt", false, 3, 0L)))
        )

        engine(LocalProvider(root.absolutePath), destination, syncMode = SyncMode.BACKUP).run(emptyList(), null)

        assertTrue("Old file with 0 mtime should be versioned", destination.renamedPaths.isNotEmpty())
        assertTrue("New file should be uploaded", destination.uploadedPaths.contains("file.txt"))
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
        syncMode: SyncMode = SyncMode.LEGACY,
        conflictRule: ConflictRule = ConflictRule.NEWER_WINS,
        versionExistingFiles: Boolean = true
    ) = SyncEngine(
        source,
        destination,
        FolderPair(
            id = 1,
            name = "security-test",
            localFolder = "source",
            syncMode = syncMode,
            direction = SyncDirection.TO_REMOTE,
            conflictRule = conflictRule,
            versionExistingFiles = versionExistingFiles,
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
        val renamedPaths = mutableListOf<Pair<String, String>>()
        private val files = entries.values.flatten().filterNot { it.isDirectory }
            .associateBy { it.relPath }.toMutableMap()
        private val directories = entries.values.flatten().filter { it.isDirectory }
            .associateBy { it.relPath }.toMutableMap()
        private val contents = files.mapValues { ByteArray(it.value.size.toInt()) }.toMutableMap()

        fun hasContent(path: String, expected: ByteArray): Boolean = contents[path]?.contentEquals(expected) == true

        override fun connect() = Unit

        override fun listDir(relDir: String): List<RemoteFile> {
            if (relDir == failingDirectory) throw IOException("Listing failed")
            val initial = entries[relDir].orEmpty().filter { entry ->
                if (entry.isDirectory) entry.relPath in directories else entry.relPath in files
            }.map { entry -> if (entry.isDirectory) directories.getValue(entry.relPath) else files.getValue(entry.relPath) }
            val initialPaths = entries.values.flatten().mapTo(HashSet()) { it.relPath }
            val added = (files.values + directories.values).filter {
                it.relPath !in initialPaths && it.relPath.substringBeforeLast('/', "") == relDir
            }
            return initial + added
        }

        override fun stat(relPath: String): RemoteFile? = files[relPath] ?: directories[relPath]
        override fun makeDir(relDir: String) {
            directories[relDir] = RemoteFile(relDir, relDir.substringAfterLast('/'), true, 0, 0)
        }
        override fun deleteFile(relPath: String) {
            deletedFiles += relPath
            files.remove(relPath)
            contents.remove(relPath)
        }
        override fun deleteDir(relDir: String) = Unit
        override fun rename(fromRel: String, toRel: String) {
            val metadata = files.remove(fromRel) ?: throw IOException("Missing test file: $fromRel")
            val content = contents.remove(fromRel) ?: throw IOException("Missing test content: $fromRel")
            files[toRel] = metadata.copy(relPath = toRel, name = toRel.substringAfterLast('/'))
            contents[toRel] = content
            renamedPaths += fromRel to toRel
        }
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
            files[relPath] = RemoteFile(relPath, relPath.substringAfterLast('/'), false, src.length(), mtime)
        }
        override fun close() = Unit
    }
}