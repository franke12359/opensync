package com.opensync.foldersync.sync

import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncStateEntry
import com.opensync.foldersync.provider.LocalProvider
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.provider.StorageProvider
import com.opensync.foldersync.util.PathUtil
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Compares the local and remote trees and performs the copies/deletions required by the
 * folder pair's operating mode, conflict rule and filters. Two-way mode uses the previous
 * [SyncStateEntry] snapshot to detect which side actually changed since the last run.
 */
class SyncEngine(
    private val local: StorageProvider,
    private val remote: StorageProvider,
    private val pair: FolderPair,
    private val tempDir: File,
    /**
     * When both sides changed a file, keep the version that loses next to it as
     * "name_(conflict_<time>).ext" instead of overwriting it. Used for shared notes folders, where
     * the loser is somebody's writing; it reaches the other side like any new file on the next run.
     */
    private val keepConflictCopies: Boolean = false
) {

    /** Provides the routine result required by the sync engine component. */
    fun interface Progress {
        /** Updates the current value and publishes the resulting state. */
        fun update(message: String, done: Int, total: Int)

        /** Provides the log result required by the sync engine component. */
        fun log(message: String) = Unit

        /** Provides the file copied result required by the sync engine component. */
        fun fileCopied(bytes: Long) = Unit

        /** Updates file and publishes the resulting state. */
        fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
            update(message, done, total)
        }
    }

    data class Result(
        val success: Boolean,
        val filesCopied: Int,
        val filesDeleted: Int,
        val conflicts: Int,
        val bytes: Long,
        val message: String,
        val newState: List<SyncStateEntry>
    )

    private var copied = 0
    private var deleted = 0
    private var conflicts = 0
    private var bytes = 0L

    private class Scan {
        val files = LinkedHashMap<String, RemoteFile>()
        val dirs = LinkedHashMap<String, RemoteFile>()
    }

    private data class MirrorCopy(val sourceRelPath: String, val destinationRelPath: String, val file: RemoteFile)

    private data class PortablePathPlan(
        val destinationBySource: Map<String, String>,
        val collisionSourcePaths: Set<String>,
        val collisionDestinationPaths: Set<String>,
        val adjustedPaths: Map<String, String>
    )

    private enum class TwoWayAction {
        UPLOAD, DOWNLOAD, CONFLICT_UPLOAD, CONFLICT_DOWNLOAD,
        DELETE_LOCAL, DELETE_REMOTE, SKIP_CONFLICT, RECORD, DROP
    }

    private data class TwoWayPlan(
        val relPath: String,
        val size: Long,
        val action: TwoWayAction,
        val localFile: RemoteFile?,
        val remoteFile: RemoteFile?
    )

    /** Provides the run result required by the sync engine component. */
    fun run(
        prevState: List<SyncStateEntry>,
        progress: Progress?,
        isCancelled: () -> Boolean = { false }
    ): Result {
        local.connect()
        try {
            remote.connect()
        } catch (e: Exception) {
            runCatching { local.close() }
            throw e
        }
        try {
            val filter = SyncFilter(pair.includeFilter, pair.excludeFilter)
            logBackup(progress, "Backup run started for '${pair.name}'.")
            logBackup(progress, "Scanning local source folder.")
            val localScan = scan(local, filter)
            logBackup(progress, "Local scan complete: ${localScan.files.size} file(s), ${localScan.dirs.size} folder(s).")
            val isTwoWay = pair.syncMode == SyncMode.TWO_WAY ||
                pair.syncMode == SyncMode.LEGACY && pair.direction == SyncDirection.TWO_WAY
            val localFilesAreOutgoing = !isTwoWay &&
                (pair.syncMode == SyncMode.BACKUP || pair.direction == SyncDirection.TO_REMOTE)
            var collisionPaths = emptySet<String>()
            var collisionDestinationPaths = emptySet<String>()
            var adjustedPaths = emptyMap<String, String>()
            var destinationBySource = emptyMap<String, String>()
            if (localFilesAreOutgoing && local is LocalProvider) {
                val portablePaths = portableDestinationPaths(localScan)
                destinationBySource = portablePaths.destinationBySource
                collisionPaths = portablePaths.collisionSourcePaths
                collisionDestinationPaths = portablePaths.collisionDestinationPaths
                adjustedPaths = portablePaths.adjustedPaths
                destinationBySource.filter { (from, to) -> from != to }.forEach { (from, to) ->
                    logBackup(progress, "Using portable destination filename: '$from' → '$to'.")
                }
                portablePaths.adjustedPaths.forEach { (from, to) ->
                    logBackup(progress, "Adjusted local filename for the portable destination: '$from' → '$to'.")
                }
                collisionPaths.sorted().forEach { path ->
                    logBackup(progress, "Skipped due to portable filename collision: '$path'.")
                }
            }
            logBackup(progress, "Scanning remote destination folder.")
            val remoteScan = scan(remote, filter)
            logBackup(progress, "Remote scan complete: ${remoteScan.files.size} file(s), ${remoteScan.dirs.size} folder(s).")
            for (sourcePath in collisionPaths) {
                localScan.files.remove(sourcePath)
            }
            for (destinationPath in collisionDestinationPaths + collisionPaths) {
                remoteScan.files.remove(destinationPath)
            }

            val stateForSync = prevState.filterNot { it.relPath in collisionPaths }
            val newState = when (pair.syncMode) {
                SyncMode.BACKUP -> {
                    mirror(
                        localScan, remoteScan, local, remote, progress, isCancelled, "↑",
                        deleteOrphans = false,
                        destinationBySource = destinationBySource,
                        protectedDestinationPaths = collisionDestinationPaths + collisionPaths
                    )
                    emptyList()
                }
                SyncMode.TWO_WAY ->
                    twoWay(localScan, remoteScan, stateForSync, progress, isCancelled)
                SyncMode.LEGACY -> when (pair.direction) {
                    SyncDirection.TO_REMOTE -> {
                        mirror(
                            localScan, remoteScan, local, remote, progress, isCancelled, "↑",
                            destinationBySource = destinationBySource,
                            protectedDestinationPaths = collisionDestinationPaths + collisionPaths
                        )
                        emptyList()
                    }
                    SyncDirection.FROM_REMOTE -> {
                        mirror(remoteScan, localScan, remote, local, progress, isCancelled, "↓")
                        emptyList()
                    }
                    SyncDirection.TWO_WAY ->
                        twoWay(localScan, remoteScan, stateForSync, progress, isCancelled)
                }
            }
            val finalState = if (isTwoWay && collisionPaths.isNotEmpty()) {
                newState + prevState.filter { it.relPath in collisionPaths }
            } else {
                newState
            }

            val summary = buildString {
                append("Copied $copied, deleted $deleted")
                if (conflicts > 0) append(", $conflicts conflict(s)")
                if (collisionPaths.isNotEmpty()) {
                    append("; skipped due to portable filename collision: ")
                    append(collisionPaths.sorted().joinToString(", "))
                }
                if (adjustedPaths.isNotEmpty()) {
                    append("; adjusted destination filename(s): ")
                    append(adjustedPaths.entries.sortedBy { it.key }.joinToString(", ") { (from, to) ->
                        "'$from' → '$to'"
                    })
                }
            }
            return Result(true, copied, deleted, conflicts, bytes, summary, finalState)
        } finally {
            runCatching { remote.close() }
            runCatching { local.close() }
        }
    }

    // --- Scanning ---

    private fun scan(p: StorageProvider, filter: SyncFilter): Scan {
        val out = Scan()
        val stack = ArrayDeque<String>()
        stack.addLast("")
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = p.listDir(dir)
            for (f in children) {
                if (f.name.isEmpty() || f.name == "." || f.name == ".." ||
                    f.name.contains('/') || f.name.contains('\\') || f.name.contains('\u0000') ||
                    f.relPath != PathUtil.childRel(dir, f.name)
                ) {
                    throw IOException("Storage provider returned an unsafe path")
                }
                if (f.isDirectory) {
                    if (filter.excludesDir(f.name)) continue
                    out.dirs[f.relPath] = f
                    if (pair.includeSubfolders) stack.addLast(f.relPath)
                } else {
                    if (!filter.acceptsFile(f.name)) continue
                    out.files[f.relPath] = f
                }
            }
        }
        return out
    }

    private fun portableDestinationPaths(scan: Scan): PortablePathPlan {
        val destinationBySource = LinkedHashMap<String, String>()
        val adjustedPaths = LinkedHashMap<String, String>()
        val destinations = HashMap<String, MutableList<String?>>()
        for (sourcePath in scan.files.keys) {
            val parent = sourcePath.substringBeforeLast('/', "")
            val originalName = PathUtil.name(sourcePath)
            val destinationName = PathUtil.portableFileName(originalName)
            val destinationPath = PathUtil.childRel(parent, destinationName)
            destinationBySource[sourcePath] = destinationPath
            destinations.getOrPut(destinationPath.lowercase(Locale.ROOT)) { mutableListOf() }
                .add(sourcePath)
            if (destinationName != originalName) adjustedPaths[sourcePath] = destinationPath
        }
        for (directoryPath in scan.dirs.keys) {
            destinations.getOrPut(directoryPath.lowercase(Locale.ROOT)) { mutableListOf() }
                .add(null)
        }

        val collisionSourcePaths = destinations.values
            .filter { it.size > 1 }
            .flatten()
            .filterNotNull()
            .toSet()
        val collisionDestinationPaths = collisionSourcePaths.mapNotNull(destinationBySource::get).toSet()
        return PortablePathPlan(
            destinationBySource,
            collisionSourcePaths,
            collisionDestinationPaths,
            adjustedPaths.filterKeys { it !in collisionSourcePaths }
        )
    }

    private fun findDestinationFile(path: String, files: Map<String, RemoteFile>): RemoteFile? =
        files[path] ?: files.values.firstOrNull { it.relPath.equals(path, ignoreCase = true) }

    private fun shouldOverwrite(source: RemoteFile, destination: RemoteFile): Boolean = when (pair.conflictRule) {
        ConflictRule.LOCAL_WINS -> true
        ConflictRule.NEWER_WINS -> destination.modifiedTime <= 0L || source.modifiedTime >= destination.modifiedTime
        ConflictRule.REMOTE_WINS, ConflictRule.SKIP -> false
    }

    private fun shouldVersionExistingTarget(
        sourcePath: String,
        destinationPath: String,
        existingPath: String
    ): Boolean = pair.versionExistingFiles && (
        pair.syncMode == SyncMode.BACKUP || sourcePath != destinationPath || existingPath != destinationPath
    )

    private fun versionedPath(
        existing: RemoteFile,
        provider: StorageProvider,
        dstFiles: Map<String, RemoteFile> = emptyMap()
    ): String {
        val name = PathUtil.name(existing.relPath)
        val mtime = if (existing.modifiedTime > 0L) existing.modifiedTime else System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH.mm.ss", Locale.US).format(Date(mtime))
        val parent = existing.relPath.substringBeforeLast('/', "")
        var index = 0
        while (true) {
            val suffix = if (index == 0) stamp else "${stamp}_$index"
            val candidate = PathUtil.childRel(parent, PathUtil.versionedFileName(name, suffix))
            if (candidate !in dstFiles && runCatching { provider.stat(candidate) }.getOrNull() == null) return candidate
            index++
        }
    }

    // --- One-way mirror (src -> dst) ---

    private fun mirror(
        src: Scan,
        dst: Scan,
        srcP: StorageProvider,
        dstP: StorageProvider,
        progress: Progress?,
        isCancelled: () -> Boolean,
        arrow: String,
        deleteOrphans: Boolean = pair.deleteOrphans,
        destinationBySource: Map<String, String> = emptyMap(),
        protectedDestinationPaths: Set<String> = emptySet()
    ) {
        val total = src.files.size
        val targetPathsLower = src.files.keys.mapTo(HashSet()) { (destinationBySource[it] ?: it).lowercase(Locale.ROOT) }
        val transferPlan = src.files.mapNotNull { (sourceRel, sourceFile) ->
            val destinationRel = destinationBySource[sourceRel] ?: sourceRel
            val destinationFile = findDestinationFile(destinationRel, dst.files)
            if (destinationFile?.isDirectory == true) {
                throw IOException("Cannot replace directory with file: '$destinationRel'")
            }
            if (destinationFile == null ||
                differs(sourceFile, destinationFile) && shouldOverwrite(sourceFile, destinationFile)
            ) {
                MirrorCopy(sourceRel, destinationRel, sourceFile)
            } else {
                logBackup(progress, "Unchanged or retained by conflict rule; not copied: '$sourceRel' (${sourceFile.size} bytes).")
                null
            }
        }.sortedWith(compareBy<MirrorCopy> { it.file.size }.thenBy { it.sourceRelPath })
        var completed = total - transferPlan.size
        progress?.update("", completed, total)
        logBackup(
            progress,
            "Backup plan: ${src.files.size} source file(s), ${transferPlan.size} transfer(s) ordered by ascending size; remote deletions are disabled."
        )
        transferPlan.forEachIndexed { index, item ->
            logBackup(
                progress,
                "Planned transfer ${index + 1}/${transferPlan.size}: '${item.sourceRelPath}' → " +
                    "'${item.destinationRelPath}' (${item.file.size} bytes)."
            )
        }
        val remoteOnlyCount = dst.files.keys.count {
            it.lowercase(Locale.ROOT) !in targetPathsLower && it !in protectedDestinationPaths
        }
        val preservedDestinationPaths = protectedDestinationPaths.toMutableSet()
        if (pair.syncMode == SyncMode.BACKUP && remoteOnlyCount > 0) {
            logBackup(progress, "Keeping $remoteOnlyCount remote-only file(s); backup mode does not delete destination files.")
        }
        for (rel in src.dirs.keys.sortedBy { depth(it) }) {
            if (!dst.dirs.containsKey(rel)) {
                dstP.makeDir(rel)
                logBackup(progress, "Created destination folder '$rel'.")
            }
        }
        for (item in transferPlan) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            val sourceRel = item.sourceRelPath
            val destinationRel = item.destinationRelPath
            val sf = item.file
            val message = "$arrow ${PathUtil.name(sourceRel)}"
            logBackup(progress, "Copy started $arrow '$sourceRel' → '$destinationRel' (${sf.size} bytes).")
            progress?.update(message, completed, total)
            val existingTarget = findDestinationFile(destinationRel, dst.files)
            if (existingTarget?.isDirectory == true) {
                throw IOException("Cannot replace directory with file: '$destinationRel'")
            }
            if (existingTarget != null && shouldVersionExistingTarget(
                    sourceRel, destinationRel, existingTarget.relPath
                )
            ) {
                val versionPath = versionedPath(existingTarget, dstP, dst.files)
                dstP.rename(existingTarget.relPath, versionPath)
                dst.files.remove(existingTarget.relPath)
                dst.files[versionPath] = existingTarget.copy(
                    relPath = versionPath,
                    name = PathUtil.name(versionPath)
                )
                preservedDestinationPaths += versionPath
                logBackup(progress, "Versioned existing destination '${existingTarget.relPath}' as '$versionPath'.")
            }
            copy(srcP, dstP, sourceRel, destinationRel, sf.size, sf.modifiedTime, progress, message, completed, total)
            copied++
            bytes += sf.size
            if (pair.syncMode == SyncMode.BACKUP) progress?.fileCopied(sf.size)
            val stored = dstP.stat(destinationRel) ?: RemoteFile(
                destinationRel, PathUtil.name(destinationRel), false, sf.size, sf.modifiedTime
            )
            dst.files[destinationRel] = stored
            completed++
            logBackup(progress, "Copy completed $arrow '$sourceRel' → '$destinationRel' (${sf.size} bytes; SHA-256 verified).")
            progress?.update("", completed, total)
        }
        if (deleteOrphans) {
            val preservedLower = preservedDestinationPaths.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
            for (rel in dst.files.keys) {
                if (rel.lowercase(Locale.ROOT) !in targetPathsLower && rel.lowercase(Locale.ROOT) !in preservedLower) {
                    dstP.deleteFile(rel)
                    deleted++
                }
            }
            for (rel in dst.dirs.keys.sortedByDescending { depth(it) }) {
                if (src.dirs.keys.none { it.equals(rel, ignoreCase = true) }) dstP.deleteDir(rel)
            }
        }
    }

    /** Provides the log backup result required by the sync engine component. */
    private fun logBackup(progress: Progress?, message: String) {
        if (pair.syncMode == SyncMode.BACKUP) progress?.log(message)
    }

    // --- Two-way ---

    private fun twoWay(
        localScan: Scan,
        remoteScan: Scan,
        prevState: List<SyncStateEntry>,
        progress: Progress?,
        isCancelled: () -> Boolean
    ): List<SyncStateEntry> {
        val state = prevState.associateBy { it.relPath }
        val newState = LinkedHashMap<String, SyncStateEntry>()

        val allPaths = LinkedHashSet<String>().apply {
            addAll(localScan.files.keys)
            addAll(remoteScan.files.keys)
            addAll(state.keys)
        }
        val plans = allPaths.map { rel ->
            val l = localScan.files[rel]
            val r = remoteScan.files[rel]
            val st = state[rel]
            val localChanged = l != null && (st == null || !sigEq(l, st.localSize, st.localMtime))
            val remoteChanged = r != null && (st == null || !sigEq(r, st.remoteSize, st.remoteMtime))
            val action = when {
                l != null && r != null -> {
                    when {
                        sameMetadata(l, r) -> TwoWayAction.RECORD
                        localChanged && !remoteChanged -> TwoWayAction.UPLOAD
                        remoteChanged && !localChanged -> TwoWayAction.DOWNLOAD
                        !localChanged && !remoteChanged -> TwoWayAction.RECORD
                        keepConflictCopies && sameContent(rel, l, r) -> TwoWayAction.RECORD
                        else -> when (pair.conflictRule) {
                            ConflictRule.NEWER_WINS -> if (l.modifiedTime >= r.modifiedTime) {
                                TwoWayAction.CONFLICT_UPLOAD
                            } else {
                                TwoWayAction.CONFLICT_DOWNLOAD
                            }
                            ConflictRule.LOCAL_WINS -> TwoWayAction.CONFLICT_UPLOAD
                            ConflictRule.REMOTE_WINS -> TwoWayAction.CONFLICT_DOWNLOAD
                            ConflictRule.SKIP -> TwoWayAction.SKIP_CONFLICT
                        }
                    }
                }
                l != null && r == null -> if (st != null && !localChanged && pair.deleteOrphans) {
                    TwoWayAction.DELETE_LOCAL
                } else {
                    TwoWayAction.UPLOAD
                }
                r != null && l == null -> if (st != null && !remoteChanged && pair.deleteOrphans) {
                    TwoWayAction.DELETE_REMOTE
                } else {
                    TwoWayAction.DOWNLOAD
                }
                else -> TwoWayAction.DROP
            }
            val size = when (action) {
                TwoWayAction.UPLOAD, TwoWayAction.CONFLICT_UPLOAD, TwoWayAction.DELETE_LOCAL -> l?.size ?: 0L
                TwoWayAction.DOWNLOAD, TwoWayAction.CONFLICT_DOWNLOAD, TwoWayAction.DELETE_REMOTE -> r?.size ?: 0L
                else -> maxOf(l?.size ?: 0L, r?.size ?: 0L)
            }
            TwoWayPlan(rel, size, action, l, r)
        }.sortedWith(compareBy<TwoWayPlan> { it.size }.thenBy { it.relPath })
        var completed = plans.count { it.action == TwoWayAction.RECORD || it.action == TwoWayAction.DROP }
        val total = plans.size
        progress?.update("", completed, total)
        for (rel in localScan.dirs.keys.sortedBy { depth(it) }) {
            if (!remoteScan.dirs.containsKey(rel)) remote.makeDir(rel)
        }
        for (rel in remoteScan.dirs.keys.sortedBy { depth(it) }) {
            if (!localScan.dirs.containsKey(rel)) local.makeDir(rel)
        }

        for (plan in plans) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            val rel = plan.relPath
            val l = plan.localFile
            val r = plan.remoteFile
            when (plan.action) {
                TwoWayAction.RECORD -> if (l != null && r != null) {
                    record(newState, rel, l.size, l.modifiedTime, r.size, r.modifiedTime)
                }
                TwoWayAction.DROP -> Unit
                TwoWayAction.UPLOAD -> uploadLocalToRemote(rel, checkNotNull(l), progress, completed, total, newState)
                TwoWayAction.DOWNLOAD -> downloadRemoteToLocal(rel, checkNotNull(r), progress, completed, total, newState)
                TwoWayAction.DELETE_LOCAL -> {
                    local.deleteFile(rel)
                    deleted++
                }
                TwoWayAction.DELETE_REMOTE -> {
                    remote.deleteFile(rel)
                    deleted++
                }
                TwoWayAction.SKIP_CONFLICT -> conflicts++
                TwoWayAction.CONFLICT_UPLOAD -> {
                    conflicts++
                    if (keepConflictCopies) remote.rename(rel, conflictName(rel))
                    uploadLocalToRemote(rel, checkNotNull(l), progress, completed, total, newState)
                }
                TwoWayAction.CONFLICT_DOWNLOAD -> {
                    conflicts++
                    if (keepConflictCopies) local.rename(rel, conflictName(rel))
                    downloadRemoteToLocal(rel, checkNotNull(r), progress, completed, total, newState)
                }
            }
            if (plan.action != TwoWayAction.RECORD && plan.action != TwoWayAction.DROP &&
                plan.action != TwoWayAction.SKIP_CONFLICT
            ) completed++
            progress?.update("", completed, total)
        }
        return newState.values.toList()
    }


    /** Byte-for-byte comparison, for files small enough that fetching the remote one is cheap. */
    private fun sameContent(rel: String, l: RemoteFile, r: RemoteFile): Boolean {
        if (l.size != r.size || l.size > MAX_COMPARE_BYTES) return false
        val a = File.createTempFile("osync", ".cmp", tempDir)
        val b = File.createTempFile("osync", ".cmp", tempDir)
        return try {
            local.download(rel, a)
            remote.download(rel, b)
            a.readBytes().contentEquals(b.readBytes())
        } catch (e: Exception) {
            false
        } finally {
            a.delete(); b.delete()
        }
    }

    /** Provides the upload local to remote result required by the sync engine component. */
    private fun uploadLocalToRemote(
        rel: String, l: RemoteFile, progress: Progress?, completed: Int, total: Int,
        newState: MutableMap<String, SyncStateEntry>
    ) {
        val message = "↑ ${PathUtil.name(rel)}"
        progress?.update(message, completed, total)
        copy(local, remote, rel, rel, l.size, l.modifiedTime, progress, message, completed, total)
        copied++; bytes += l.size
        val rf = remote.stat(rel)
        record(newState, rel, l.size, l.modifiedTime, rf?.size ?: l.size, rf?.modifiedTime ?: l.modifiedTime)
    }

    /** Provides the download remote to local result required by the sync engine component. */
    private fun downloadRemoteToLocal(
        rel: String, r: RemoteFile, progress: Progress?, completed: Int, total: Int,
        newState: MutableMap<String, SyncStateEntry>
    ) {
        val message = "↓ ${PathUtil.name(rel)}"
        progress?.update(message, completed, total)
        copy(remote, local, rel, rel, r.size, r.modifiedTime, progress, message, completed, total)
        copied++; bytes += r.size
        val lf = local.stat(rel)
        record(newState, rel, lf?.size ?: r.size, lf?.modifiedTime ?: r.modifiedTime, r.size, r.modifiedTime)
    }

    /** Provides the record result required by the sync engine component. */
    private fun record(
        map: MutableMap<String, SyncStateEntry>, rel: String,
        localSize: Long, localMtime: Long, remoteSize: Long, remoteMtime: Long
    ) {
        map[rel] = SyncStateEntry(pair.id, rel, localSize, localMtime, remoteSize, remoteMtime)
    }

    // --- Copy primitive ---

    private fun copy(
        from: StorageProvider,
        to: StorageProvider,
        sourceRel: String,
        destinationRel: String,
        expectedSize: Long,
        mtime: Long,
        progress: Progress?,
        message: String,
        done: Int,
        total: Int
    ) {
        val source = File.createTempFile("osync-source", ".tmp", tempDir)
        val destination = File.createTempFile("osync-destination", ".tmp", tempDir)
        var previous: File? = null
        var lastFilePercent = -1
        /** Produces report file progress for the sync engine workflow. */
        fun reportFileProgress(percent: Int) {
            val boundedPercent = percent.coerceIn(0, 100)
            if (boundedPercent > lastFilePercent) {
                lastFilePercent = boundedPercent
                progress?.updateFile(message, done, total, boundedPercent)
            }
        }
        /** Produces percent for for the sync engine workflow. */
        fun percentFor(bytes: Long, start: Int, span: Int): Int =
            if (expectedSize <= 0L) start + span
            else start + ((bytes.coerceIn(0L, expectedSize).toDouble() / expectedSize) * span).toInt()

        try {
            from.download(sourceRel, source) { received -> reportFileProgress(percentFor(received, 0, 50)) }
            if (source.length() != expectedSize) {
                throw IOException(
                    "Downloaded size mismatch for '$sourceRel': expected $expectedSize bytes, received ${source.length()}"
                )
            }
            reportFileProgress(50)
            val expectedDigest = sha256(source)

            val existing = to.stat(destinationRel)
            if (existing?.isDirectory == true) throw IOException("Cannot replace directory with file: '$destinationRel'")
            val previousDigest = if (existing != null) {
                File.createTempFile("osync-previous", ".tmp", tempDir).also { backup ->
                    previous = backup
                    to.download(destinationRel, backup)
                    if (backup.length() != existing.size) {
                        throw IOException("Could not safely preserve existing file '$destinationRel' before replacement")
                    }
                }.let(::sha256)
            } else {
                null
            }

            try {
                to.upload(source, destinationRel, mtime) { sent -> reportFileProgress(percentFor(sent, 50, 50)) }
                reportFileProgress(100)
                to.download(destinationRel, destination)
                if (destination.length() != expectedSize || !expectedDigest.contentEquals(sha256(destination))) {
                    throw IOException("SHA-256 integrity verification failed for '$destinationRel'")
                }
            } catch (failure: Exception) {
                val backup = previous
                if (backup != null && previousDigest != null && existing != null) {
                    try {
                        to.upload(backup, destinationRel, existing.modifiedTime)
                        to.download(destinationRel, destination)
                        if (destination.length() != backup.length() ||
                            !previousDigest.contentEquals(sha256(destination))
                        ) {
                            throw IOException("Could not verify restoration of previous file '$destinationRel'")
                        }
                    } catch (restoreFailure: Exception) {
                        failure.addSuppressed(restoreFailure)
                        throw IOException(
                            "Sync failed for '$destinationRel'; restoring the previous destination also failed: " +
                                (restoreFailure.message ?: restoreFailure.javaClass.simpleName),
                            failure
                        )
                    }
                }
                throw failure
            }
        } finally {
            source.delete()
            destination.delete()
            previous?.delete()
        }
    }

    /** Provides the sha256 result required by the sync engine component. */
    private fun sha256(file: File): ByteArray = file.inputStream().buffered().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest()
    }

    /**
     * One-way mirror semantics: the source is authoritative. A destination timestamp that is
     * newer than the source must not suppress a copy; any meaningful timestamp difference means
     * the destination may contain a different version. Compare only when both providers expose
     * a timestamp, because 0 means "unknown" for some storage backends.
     */
    private fun differs(src: RemoteFile, dst: RemoteFile): Boolean =
        src.size != dst.size || timestampsDiffer(src.modifiedTime, dst.modifiedTime)

    /** Provides the same metadata result required by the sync engine component. */
    private fun sameMetadata(a: RemoteFile, b: RemoteFile): Boolean =
        a.size == b.size && !timestampsDiffer(a.modifiedTime, b.modifiedTime)

    /** Provides the timestamps differ result required by the sync engine component. */
    private fun timestampsDiffer(a: Long, b: Long): Boolean =
        a > 0L && b > 0L && abs(a - b) > TOL

    /** Provides the sig eq result required by the sync engine component. */
    private fun sigEq(f: RemoteFile, size: Long, mtime: Long): Boolean =
        f.size == size && !timestampsDiffer(f.modifiedTime, mtime)

    /** Provides the depth result required by the sync engine component. */
    private fun depth(rel: String): Int = rel.count { it == '/' }

    companion object {
        /**
         * Timestamp granularity tolerance in milliseconds. SMB/NAS filesystems may round
         * modification times; 2 seconds avoids needless repeat uploads while still detecting
         * meaningful differences. Same-size content changes with unchanged/unknown mtimes require
         * optional content hashing and cannot be proven from metadata alone.
         */
        private const val TOL = 2000L
        private const val MAX_COMPARE_BYTES = 1L shl 20

        /** Adds a timestamped conflict copy without changing the source filename. */
        fun conflictName(rel: String): String {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH.mm.ss", Locale.US).format(Date())
            val name = PathUtil.name(rel)
            val portableName = PathUtil.portableFileName(name)
            return rel.removeSuffix(name) + PathUtil.versionedFileName(portableName, "conflict_$stamp")
        }
    }
}
