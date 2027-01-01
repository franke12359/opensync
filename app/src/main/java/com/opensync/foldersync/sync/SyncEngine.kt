package com.opensync.foldersync.sync

import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.SyncMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncStateEntry
import com.opensync.foldersync.data.SyncSourceSnapshotEntry
import com.opensync.foldersync.provider.LocalProvider
import com.opensync.foldersync.provider.MultiLocalProvider
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.provider.StorageProvider
import com.opensync.foldersync.util.PathUtil
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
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
    private val keepConflictCopies: Boolean = false,
    private val directoryCoordinator: SyncDirectoryCoordinator? = null
) {

    /** Provides the routine result required by the sync engine component. */
    fun interface Progress {
        /** Updates the current value and publishes the resulting state. */
        fun update(message: String, done: Int, total: Int)

        /** Publishes a connection or scan phase before the total file count is known. */
        fun phase(message: String) = Unit

        /** Provides the log result required by the sync engine component. */
        fun log(message: String) = Unit

        /** Records a log entry that belongs only in the detailed sync log. */
        fun logDetail(message: String) = Unit

        /** Publishes and records a warning that should be visible to the user. */
        fun warning(message: String) = log(message)

        /** Records diagnostic details without showing them as a user-facing warning. */
        fun diagnostic(message: String) = log(message)

        /** Reports the total accepted file entries found in both scans. */
        fun filesScanned(count: Int) = Unit

        /** Provides the file copied result required by the sync engine component. */
        fun fileCopied(bytes: Long) = Unit

        /** Updates file and publishes the resulting state. */
        fun updateFile(message: String, done: Int, total: Int, filePercent: Int) {
            update(message, done, total)
        }

        /** Publishes the current destination path and cumulative transferred bytes. */
        fun updateTransfer(
            message: String,
            destinationDirectory: String,
            done: Int,
            total: Int,
            filePercent: Int,
            transferredBytes: Long
        ) {
            updateFile(message, done, total, filePercent)
        }
    }

    data class Result(
        val success: Boolean,
        val filesCopied: Int,
        val filesDeleted: Int,
        val conflicts: Int,
        val bytes: Long,
        val message: String,
        val newState: List<SyncStateEntry>,
        val filesChecked: Int = 0,
        val destinationSnapshot: List<RemoteFile>? = null,
        val sourceSnapshot: List<SyncSourceSnapshotEntry>? = null
    )

    private var copied = 0
    private var deleted = 0
    private var conflicts = 0
    private var bytes = 0L
    private val directoryClaims = LinkedHashMap<String, SyncDirectoryCoordinator.Claim>()
    private val skippedDirectories = LinkedHashMap<String, Int>()
    private val coordinationTimeouts = LinkedHashSet<String>()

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
        val localRelPath: String,
        val remoteRelPath: String,
        val size: Long,
        val action: TwoWayAction,
        val localFile: RemoteFile?,
        val remoteFile: RemoteFile?
    )

    /** Provides the run result required by the sync engine component. */
    fun run(
        prevState: List<SyncStateEntry>,
        progress: Progress?,
        isCancelled: () -> Boolean = { false },
        cachedDestination: List<RemoteFile>? = null
    ): Result {
        directoryClaims.clear()
        skippedDirectories.clear()
        coordinationTimeouts.clear()
        if (isCancelled()) throw InterruptedException("Sync cancelled")
        val isIncoming = pair.syncMode == SyncMode.RESTORE ||
            pair.syncMode == SyncMode.LEGACY && pair.direction == SyncDirection.FROM_REMOTE
        val localSide = if (isIncoming) "Android destination" else "local source"
        val remoteSide = if (isIncoming) "remote source" else "remote destination"
        progress?.phase("Connecting to $localSide…")
        local.connect()
        try {
            progress?.phase("Connecting to $remoteSide…")
            remote.connect()
        } catch (e: Exception) {
            runCatching { local.close() }
            throw e
        }
        try {
            val filter = SyncFilter(pair.includeFilter, pair.excludeFilter, pair.ignoreDotFiles)
            logBackup(progress, "Sync run started for '${pair.name}'.")
            logBackup(progress, "Scanning $localSide folder.")
            progress?.phase("Scanning $localSide folder…")
            val localScan = scan(local, filter, isCancelled)
            logBackup(progress, "$localSide scan complete: ${localScan.files.size} file(s), ${localScan.dirs.size} folder(s).")
            val sourceSnapshot = if (SourceSnapshotPolicy.isEligible(pair)) {
                (localScan.files.values + localScan.dirs.values).map { entry ->
                    SyncSourceSnapshotEntry(pair.id, entry.relPath, entry.isDirectory, entry.size, entry.modifiedTime)
                }.sortedBy { it.relPath }
            } else {
                null
            }
            val isTwoWay = pair.syncMode == SyncMode.TWO_WAY ||
                pair.syncMode == SyncMode.LEGACY && pair.direction == SyncDirection.TWO_WAY
            val localFilesAreOutgoing = !isTwoWay &&
                (pair.syncMode == SyncMode.BACKUP || pair.direction == SyncDirection.TO_REMOTE)
            var collisionPaths = emptySet<String>()
            var collisionDestinationPaths = emptySet<String>()
            var destinationBySource = emptyMap<String, String>()
            if (localFilesAreOutgoing && (local is LocalProvider || local is MultiLocalProvider)) {
                val portablePaths = portableDestinationPaths(localScan)
                destinationBySource = portablePaths.destinationBySource
                collisionPaths = portablePaths.collisionSourcePaths
                collisionDestinationPaths = portablePaths.collisionDestinationPaths
                portablePaths.adjustedPaths.forEach { (from, to) ->
                    logBackupDetail(progress, "Adjusted local filename for the portable destination: '$from' → '$to'.")
                }
                collisionPaths.sorted().forEach { path ->
                    logBackup(progress, "Skipped due to portable filename collision: '$path'.")
                }
            }
            val cachedScan = cachedDestination?.let { scanSnapshot(it, filter) }
            val usingCachedDestination = cachedScan != null
            if (cachedScan != null) {
                logBackup(
                    progress,
                    "Reusing saved destination metadata: ${cachedScan.files.size} file(s), " +
                        "${cachedScan.dirs.size} folder(s); destination scan skipped."
                )
            } else {
                if (cachedDestination != null) {
                    logBackup(progress, "Saved destination metadata was invalid; performing a fresh destination scan.")
                }
                logBackup(progress, "Scanning $remoteSide folder.")
                progress?.phase("Scanning $remoteSide folder…")
            }
            val remoteScan = cachedScan ?: scan(remote, filter, isCancelled)
            if (!usingCachedDestination) {
                logBackup(progress, "$remoteSide scan complete: ${remoteScan.files.size} file(s), ${remoteScan.dirs.size} folder(s).")
            }
            val trackedState = prevState.filterNot { state ->
                pair.ignoreDotFiles && state.relPath.split('/').any { it.startsWith('.') }
            }
            val normalizedRemotePaths = if (isTwoWay) {
                normalizedRemotePathByLocal(localScan, remoteScan, trackedState)
            } else {
                emptyMap()
            }
            normalizedRemotePaths.forEach { (localPath, remotePath) ->
                logBackup(progress, "Matched normalized filename '$localPath' → '$remotePath'.")
            }
            val filesChecked = localScan.files.size + if (usingCachedDestination) 0 else remoteScan.files.size
            progress?.filesScanned(filesChecked)
            val dateOnlyRemoteFile = remoteScan.files.values.firstOrNull { !it.modifiedTimeHasTimeOfDay }
            if (dateOnlyRemoteFile != null) {
                val message = if (pair.versionExistingFiles) {
                    "FTP returned a file date without a time for '${dateOnlyRemoteFile.relPath}'; " +
                        "versioning is enabled, so synchronization was aborted before copying."
                } else {
                    "FTP returned a file date without a time for '${dateOnlyRemoteFile.relPath}'; " +
                        "the timestamp may be imprecise."
                }
                progress?.warning(message)
                dateOnlyRemoteFile.timestampDiagnostic?.let { listing ->
                    progress?.diagnostic("FTP directory listing for '${dateOnlyRemoteFile.relPath}': $listing")
                }
                if (pair.versionExistingFiles) throw IOException(message)
            }
            for (sourcePath in collisionPaths) {
                localScan.files.remove(sourcePath)
            }
            for (destinationPath in collisionDestinationPaths + collisionPaths) {
                remoteScan.files.remove(destinationPath)
            }

            val stateForSync = trackedState.filterNot { it.relPath in collisionPaths }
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
                SyncMode.RESTORE -> {
                    mirror(
                        remoteScan, localScan, remote, local, progress, isCancelled, "↓",
                        deleteOrphans = false
                    )
                    emptyList()
                }
                SyncMode.TWO_WAY ->
                    twoWay(localScan, remoteScan, stateForSync, normalizedRemotePaths, progress, isCancelled)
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
                        twoWay(localScan, remoteScan, stateForSync, normalizedRemotePaths, progress, isCancelled)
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
                if (skippedDirectories.isNotEmpty()) {
                    append("; skipped due to another sync job: ")
                    append(skippedDirectories.entries.joinToString(", ") { (directory, count) ->
                        "$count operation(s) in '${directory.ifBlank { "." }}'"
                    })
                }
                if (coordinationTimeouts.isNotEmpty()) {
                    append("; coordination timeout, continued without reservation: ")
                    append(coordinationTimeouts.joinToString(", ") { "'${it.ifBlank { "." }}'" })
                }
                if (collisionPaths.isNotEmpty()) {
                    append("; skipped due to portable filename collision: ")
                    append(collisionPaths.sorted().joinToString(", "))
                }
            }
            val destinationSnapshot = if (DestinationSnapshotPolicy.shouldStore(pair)) {
                remoteScan.files.values.toList() + remoteScan.dirs.values
            } else {
                null
            }
            return Result(
                true, copied, deleted, conflicts, bytes, summary, finalState, filesChecked,
                destinationSnapshot, sourceSnapshot
            )
        } finally {
            directoryClaims.values.forEach { runCatching { it.close() } }
            directoryClaims.clear()
            runCatching { remote.close() }
            runCatching { local.close() }
        }
    }

    private fun claimDestinationDirectory(
        destination: StorageProvider,
        directory: String,
        progress: Progress?
    ): Boolean {
        val location = destination.coordinationLocation(directory) ?: return true
        if (directoryClaims.containsKey(location)) return true
        val coordinator = directoryCoordinator ?: return true
        return when (val result = coordinator.claim(location)) {
            is SyncDirectoryCoordinator.ClaimResult.Acquired -> {
                directoryClaims[location] = result.claim
                true
            }
            SyncDirectoryCoordinator.ClaimResult.Busy -> {
                val count = skippedDirectories.getOrDefault(directory, 0) + 1
                skippedDirectories[directory] = count
                if (count == 1) {
                    logBackup(
                        progress,
                        "Skipped destination directory '${directory.ifBlank { "." }}': another sync job is already processing it."
                    )
                }
                false
            }
            is SyncDirectoryCoordinator.ClaimResult.TimedOut -> {
                if (coordinationTimeouts.add(directory)) {
                    logBackup(
                        progress,
                        "Directory coordination timed out for '${directory.ifBlank { "." }}' " +
                            "(${result.reason}); continuing without a reservation."
                    )
                }
                true
            }
        }
    }

    // --- Scanning ---

    private fun scan(p: StorageProvider, filter: SyncFilter, isCancelled: () -> Boolean): Scan {
        val out = Scan()
        val stack = ArrayDeque<String>()
        stack.addLast("")
        while (stack.isNotEmpty()) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            val dir = stack.removeLast()
            val children = p.listDir(dir)
            for (f in children) {
                if (isCancelled()) throw InterruptedException("Sync cancelled")
                if (f.name.isEmpty() || f.name == "." || f.name == ".." ||
                    f.name.contains('/') || f.name.contains('\\') || f.name.contains('\u0000') ||
                    f.relPath != PathUtil.childRel(dir, f.name)
                ) {
                    throw IOException("Storage provider returned an unsafe path")
                }
                if (f.isDirectory) {
                    val sourceRoot = p is MultiLocalProvider && dir.isEmpty()
                    if (!sourceRoot && !filter.acceptsDirectory(f.name)) continue
                    out.dirs[f.relPath] = f
                    if (pair.includeSubfolders || sourceRoot) stack.addLast(f.relPath)
                } else {
                    if (!filter.acceptsFile(f.name)) continue
                    out.files[f.relPath] = f
                }
            }
        }
        return out
    }

    private fun scanSnapshot(entries: List<RemoteFile>, filter: SyncFilter): Scan? {
        val out = Scan()
        for (entry in entries) {
            val name = entry.name
            val parent = entry.relPath.substringBeforeLast('/', "")
            if (name.isEmpty() || name == "." || name == ".." ||
                name.contains('/') || name.contains('\\') || name.contains('\u0000') ||
                entry.relPath != PathUtil.childRel(parent, name)
            ) {
                return null
            }
            if (entry.isDirectory) {
                if (filter.acceptsDirectory(name)) out.dirs[entry.relPath] = entry
            } else if (filter.acceptsFile(name)) {
                out.files[entry.relPath] = entry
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

    private fun normalizedRemotePathByLocal(
        localScan: Scan,
        remoteScan: Scan,
        prevState: List<SyncStateEntry>
    ): Map<String, String> {
        val candidates = (localScan.files.keys + prevState.map { it.relPath }).distinct()
        val matches = candidates.mapNotNull { localPath ->
            val localName = PathUtil.name(localPath)
            val portableName = PathUtil.portableFileName(localName)
            if (portableName == localName) return@mapNotNull null

            val remotePath = PathUtil.childRel(localPath.substringBeforeLast('/', ""), portableName)
            if (remoteScan.files.keys.any { it.equals(localPath, ignoreCase = true) }) return@mapNotNull null
            val remoteMatches = remoteScan.files.values.filter { it.relPath.equals(remotePath, ignoreCase = true) }
            if (remoteMatches.size == 1) localPath to remoteMatches.single().relPath else null
        }
        val targetCounts = matches.groupingBy { it.second.lowercase(Locale.ROOT) }.eachCount()
        return matches.filter { (_, remotePath) -> targetCounts[remotePath.lowercase(Locale.ROOT)] == 1 }
            .toMap()
    }

    private fun findDestinationFile(path: String, files: Map<String, RemoteFile>): RemoteFile? =
        files[path] ?: files.values.firstOrNull { it.relPath.equals(path, ignoreCase = true) }

    private fun <T> sortByDestinationDirectory(
        items: List<T>,
        directoryOf: (T) -> String?,
        withinDirectory: Comparator<T>
    ): List<T> {
        val directoryCounts = items.mapNotNull { directoryOf(it)?.lowercase(Locale.ROOT) }
            .groupingBy { it }
            .eachCount()
        return items.sortedWith(
            compareByDescending<T> { item ->
                directoryOf(item)?.lowercase(Locale.ROOT)?.let { directoryCounts[it] } ?: -1
            }.thenBy { directoryOf(it)?.lowercase(Locale.ROOT).orEmpty() }
                .then(withinDirectory)
        )
    }

    private fun twoWayDestinationDirectory(plan: TwoWayPlan): String? = when (plan.action) {
        TwoWayAction.UPLOAD, TwoWayAction.CONFLICT_UPLOAD, TwoWayAction.DELETE_REMOTE ->
            plan.remoteRelPath.substringBeforeLast('/', "")
        TwoWayAction.DOWNLOAD, TwoWayAction.CONFLICT_DOWNLOAD, TwoWayAction.DELETE_LOCAL ->
            plan.localRelPath.substringBeforeLast('/', "")
        else -> null
    }

    private fun isUnchangedOneWayFile(source: RemoteFile, destination: RemoteFile): Boolean =
        (pair.syncMode == SyncMode.BACKUP || pair.syncMode == SyncMode.RESTORE) &&
            source.size == destination.size &&
            destination.modifiedTimeHasTimeOfDay &&
            sameMinute(source.modifiedTime, destination.modifiedTime)

    private fun shouldOverwrite(source: RemoteFile, destination: RemoteFile): Boolean = when (pair.conflictRule) {
        ConflictRule.LOCAL_WINS -> pair.syncMode != SyncMode.RESTORE
        ConflictRule.NEWER_WINS -> when {
            destination.modifiedTime <= 0L -> true
            !destination.modifiedTimeHasTimeOfDay -> isDateAfter(source.modifiedTime, destination.modifiedTime)
            else -> source.modifiedTime > destination.modifiedTime
        }
        ConflictRule.REMOTE_WINS -> pair.syncMode == SyncMode.RESTORE
        ConflictRule.SKIP -> false
    }

    private fun isDateAfter(candidate: Long, baseline: Long): Boolean {
        val candidateDate = Calendar.getInstance().apply { timeInMillis = candidate }
        val baselineDate = Calendar.getInstance().apply { timeInMillis = baseline }
        val candidateYear = candidateDate.get(Calendar.YEAR)
        val baselineYear = baselineDate.get(Calendar.YEAR)
        return candidateYear > baselineYear ||
            candidateYear == baselineYear && candidateDate.get(Calendar.DAY_OF_YEAR) > baselineDate.get(Calendar.DAY_OF_YEAR)
    }

    private fun shouldVersionExistingTarget(
        sourcePath: String,
        destinationPath: String,
        existingPath: String
    ): Boolean = pair.versionExistingFiles && (
        pair.syncMode == SyncMode.BACKUP || pair.syncMode == SyncMode.RESTORE ||
            sourcePath != destinationPath || existingPath != destinationPath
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
        var unchangedFileCount = 0
        val transferPlan = src.files.mapNotNull { (sourceRel, sourceFile) ->
            val destinationRel = destinationBySource[sourceRel] ?: sourceRel
            val destinationFile = findDestinationFile(destinationRel, dst.files)
            if (destinationFile?.isDirectory == true) {
                throw IOException("Cannot replace directory with file: '$destinationRel'")
            }
            val unchangedBackup = destinationFile != null && isUnchangedOneWayFile(sourceFile, destinationFile)
            val metadataDiffers = destinationFile != null && differs(sourceFile, destinationFile)
            val overwriteAllowed = destinationFile != null && shouldOverwrite(sourceFile, destinationFile)
            if (destinationFile == null || !unchangedBackup && metadataDiffers && overwriteAllowed) {
                MirrorCopy(sourceRel, destinationRel, sourceFile)
            } else {
                val reason = when {
                    unchangedBackup -> "source and destination size and timestamp match"
                    !metadataDiffers -> "source and destination metadata already match"
                    else -> "conflict rule ${pair.conflictRule} retains the destination"
                }
                if (unchangedBackup) {
                    unchangedFileCount++
                } else {
                    logBackup(progress, "Not copied '$sourceRel' → '$destinationRel': $reason.")
                }
                null
            }
        }.let { copies ->
            sortByDestinationDirectory(
                copies,
                { it.destinationRelPath.substringBeforeLast('/', "") },
                compareBy<MirrorCopy> { it.file.size }.thenBy { it.sourceRelPath }
            )
        }
        if (unchangedFileCount > 0) {
            logBackup(
                progress,
                "Skipped $unchangedFileCount file(s): source and destination size and timestamp match."
            )
        }
        val availableTransfers = transferPlan.filter { item ->
            claimDestinationDirectory(dstP, item.destinationRelPath.substringBeforeLast('/', ""), progress)
        }
        var completed = total - transferPlan.size + transferPlan.size - availableTransfers.size
        progress?.update("", completed, total)
        val deletionSummary = when (pair.syncMode) {
            SyncMode.BACKUP -> "remote deletions are disabled."
            SyncMode.RESTORE -> "Android destination deletions are disabled."
            else -> "destination deletions are ${if (deleteOrphans) "enabled" else "disabled"}."
        }
        logBackup(
            progress,
            "Sync plan: ${src.files.size} source file(s), ${transferPlan.size} transfer(s) grouped by destination directory " +
                "with the most entries first; files within each directory are ordered by ascending size; $deletionSummary"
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
        } else if (pair.syncMode == SyncMode.RESTORE && remoteOnlyCount > 0) {
            logBackup(progress, "Keeping $remoteOnlyCount Android-only file(s); restore mode does not delete destination files.")
        }
        for (rel in src.dirs.keys.sortedBy { depth(it) }) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            if (!claimDestinationDirectory(dstP, rel, progress)) continue
            if (!dst.dirs.containsKey(rel)) {
                dstP.makeDir(rel)
                dst.dirs[rel] = RemoteFile(rel, PathUtil.name(rel), true, 0L, 0L)
                logBackup(progress, "Created destination folder '$rel'.")
            }
        }
        for (item in availableTransfers) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            val sourceRel = item.sourceRelPath
            val destinationRel = item.destinationRelPath
            val sf = item.file
            val message = "$arrow ${PathUtil.name(sourceRel)} → ${PathUtil.name(destinationRel)}"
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
            copy(
                srcP, dstP, sourceRel, destinationRel, sf.size, sf.modifiedTime,
                progress, message, completed, total, isCancelled
            )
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
                if (isCancelled()) throw InterruptedException("Sync cancelled")
                if (rel.lowercase(Locale.ROOT) !in targetPathsLower && rel.lowercase(Locale.ROOT) !in preservedLower) {
                    if (!claimDestinationDirectory(dstP, rel.substringBeforeLast('/', ""), progress)) continue
                    dstP.deleteFile(rel)
                    dst.files.remove(rel)
                    deleted++
                }
            }
            for (rel in dst.dirs.keys.sortedByDescending { depth(it) }.toList()) {
                if (isCancelled()) throw InterruptedException("Sync cancelled")
                if (src.dirs.keys.none { it.equals(rel, ignoreCase = true) }) {
                    if (!claimDestinationDirectory(dstP, rel, progress)) continue
                    dstP.deleteDir(rel)
                    dst.dirs.remove(rel)
                }
            }
        }
    }

    /** Provides the log backup result required by the sync engine component. */
    private fun logBackup(progress: Progress?, message: String) {
        progress?.log(message)
    }

    private fun logBackupDetail(progress: Progress?, message: String) {
        progress?.logDetail(message)
    }

    // --- Two-way ---

    private fun twoWay(
        localScan: Scan,
        remoteScan: Scan,
        prevState: List<SyncStateEntry>,
        normalizedRemotePaths: Map<String, String>,
        progress: Progress?,
        isCancelled: () -> Boolean
    ): List<SyncStateEntry> {
        val state = prevState.associateBy { it.relPath }
        val newState = LinkedHashMap<String, SyncStateEntry>()
        val normalizedRemotePathSet = normalizedRemotePaths.values.toSet()

        val allPaths = LinkedHashSet<String>().apply {
            addAll(localScan.files.keys)
            addAll(remoteScan.files.keys.filterNot { it in normalizedRemotePathSet })
            addAll(state.keys)
        }
        val plans = allPaths.map { rel ->
            val l = localScan.files[rel]
            val remoteRelPath = normalizedRemotePaths[rel] ?: rel
            val r = remoteScan.files[remoteRelPath]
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
                        keepConflictCopies && sameContent(rel, remoteRelPath, l, r) -> TwoWayAction.RECORD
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
            TwoWayPlan(rel, rel, remoteRelPath, size, action, l, r)
        }.let { unsortedPlans ->
            sortByDestinationDirectory(
                unsortedPlans,
                ::twoWayDestinationDirectory,
                compareBy<TwoWayPlan> { it.size }.thenBy { it.relPath }
            )
        }
        var completed = plans.count { it.action == TwoWayAction.RECORD || it.action == TwoWayAction.DROP }
        val total = plans.size
        progress?.update("", completed, total)
        val directoryEntryCounts = plans.mapNotNull(::twoWayDestinationDirectory)
            .map { it.lowercase(Locale.ROOT) }
            .groupingBy { it }
            .eachCount()
        val directoriesToCreate = mutableListOf<Pair<StorageProvider, String>>()
        for (rel in localScan.dirs.keys) {
            if (!remoteScan.dirs.containsKey(rel)) directoriesToCreate.add(remote to rel)
        }
        for (rel in remoteScan.dirs.keys) {
            if (!localScan.dirs.containsKey(rel)) directoriesToCreate.add(local to rel)
        }
        val orderedDirectoriesToCreate = directoriesToCreate.sortedWith(
            compareBy<Pair<StorageProvider, String>> { depth(it.second) }
                .thenByDescending { directoryEntryCounts[it.second.lowercase(Locale.ROOT)] ?: 0 }
                .thenBy { it.second.lowercase(Locale.ROOT) }
        )
        for ((destination, rel) in orderedDirectoriesToCreate) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            if (claimDestinationDirectory(destination, rel, progress)) {
                destination.makeDir(rel)
            }
        }

        for (plan in plans) {
            if (isCancelled()) throw InterruptedException("Sync cancelled")
            val rel = plan.relPath
            val l = plan.localFile
            val r = plan.remoteFile
            val destination = when (plan.action) {
                TwoWayAction.UPLOAD, TwoWayAction.CONFLICT_UPLOAD, TwoWayAction.DELETE_REMOTE ->
                    remote to plan.remoteRelPath.substringBeforeLast('/', "")
                TwoWayAction.DOWNLOAD, TwoWayAction.CONFLICT_DOWNLOAD, TwoWayAction.DELETE_LOCAL ->
                    local to plan.localRelPath.substringBeforeLast('/', "")
                else -> null
            }
            if (destination != null && !claimDestinationDirectory(destination.first, destination.second, progress)) {
                state[rel]?.let { newState[rel] = it }
                completed++
                progress?.update("", completed, total)
                continue
            }
            when (plan.action) {
                TwoWayAction.RECORD -> if (l != null && r != null) {
                    record(newState, rel, l.size, l.modifiedTime, r.size, r.modifiedTime)
                }
                TwoWayAction.DROP -> Unit
                TwoWayAction.UPLOAD -> uploadLocalToRemote(
                    rel, plan.localRelPath, plan.remoteRelPath, checkNotNull(l),
                    progress, completed, total, newState, isCancelled
                )
                TwoWayAction.DOWNLOAD -> downloadRemoteToLocal(
                    rel, plan.localRelPath, plan.remoteRelPath, checkNotNull(r),
                    progress, completed, total, newState, isCancelled
                )
                TwoWayAction.DELETE_LOCAL -> {
                    local.deleteFile(plan.localRelPath)
                    deleted++
                }
                TwoWayAction.DELETE_REMOTE -> {
                    remote.deleteFile(plan.remoteRelPath)
                    deleted++
                }
                TwoWayAction.SKIP_CONFLICT -> {
                    conflicts++
                    logBackup(progress, "Not synchronized '$rel': both copies changed and conflict rule SKIP kept them separate.")
                }
                TwoWayAction.CONFLICT_UPLOAD -> {
                    conflicts++
                    if (keepConflictCopies) {
                        remote.rename(plan.remoteRelPath, conflictName(plan.remoteRelPath))
                    }
                    uploadLocalToRemote(
                        rel, plan.localRelPath, plan.remoteRelPath, checkNotNull(l),
                        progress, completed, total, newState, isCancelled
                    )
                }
                TwoWayAction.CONFLICT_DOWNLOAD -> {
                    conflicts++
                    if (keepConflictCopies) local.rename(plan.localRelPath, conflictName(plan.localRelPath))
                    downloadRemoteToLocal(
                        rel, plan.localRelPath, plan.remoteRelPath, checkNotNull(r),
                        progress, completed, total, newState, isCancelled
                    )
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
    private fun sameContent(localRelPath: String, remoteRelPath: String, l: RemoteFile, r: RemoteFile): Boolean {
        if (l.size != r.size || l.size > MAX_COMPARE_BYTES) return false
        val a = File.createTempFile("osync", ".cmp", tempDir)
        val b = File.createTempFile("osync", ".cmp", tempDir)
        return try {
            local.download(localRelPath, a)
            downloadWithRecovery(remote, remoteRelPath, b, null, null)
            a.readBytes().contentEquals(b.readBytes())
        } catch (e: RemoteTransferTimeoutException) {
            throw e
        } catch (e: Exception) {
            false
        } finally {
            a.delete(); b.delete()
        }
    }

    /** Provides the upload local to remote result required by the sync engine component. */
    private fun uploadLocalToRemote(
        stateRelPath: String, localRelPath: String, remoteRelPath: String, l: RemoteFile,
        progress: Progress?, completed: Int, total: Int,
        newState: MutableMap<String, SyncStateEntry>, isCancelled: () -> Boolean
    ) {
        val message = "↑ ${PathUtil.name(localRelPath)} → ${PathUtil.name(remoteRelPath)}"
        progress?.update(message, completed, total)
        copy(
            local, remote, localRelPath, remoteRelPath, l.size, l.modifiedTime,
            progress, message, completed, total, isCancelled
        )
        copied++; bytes += l.size
        val rf = remote.stat(remoteRelPath)
        record(
            newState, stateRelPath, l.size, l.modifiedTime,
            rf?.size ?: l.size, rf?.modifiedTime ?: l.modifiedTime
        )
    }

    /** Provides the download remote to local result required by the sync engine component. */
    private fun downloadRemoteToLocal(
        stateRelPath: String, localRelPath: String, remoteRelPath: String, r: RemoteFile,
        progress: Progress?, completed: Int, total: Int,
        newState: MutableMap<String, SyncStateEntry>, isCancelled: () -> Boolean
    ) {
        val message = "↓ ${PathUtil.name(remoteRelPath)} → ${PathUtil.name(localRelPath)}"
        progress?.update(message, completed, total)
        copy(
            remote, local, remoteRelPath, localRelPath, r.size, r.modifiedTime,
            progress, message, completed, total, isCancelled
        )
        copied++; bytes += r.size
        val lf = local.stat(localRelPath)
        record(
            newState, stateRelPath, lf?.size ?: r.size, lf?.modifiedTime ?: r.modifiedTime,
            r.size, r.modifiedTime
        )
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
        total: Int,
        isCancelled: () -> Boolean
    ) {
        val source = File.createTempFile("osync-source", ".tmp", tempDir)
        val destination = File.createTempFile("osync-destination", ".tmp", tempDir)
        var previous: File? = null
        var lastFilePercent = -1
        /** Produces report file progress for the sync engine workflow. */
        fun reportFileProgress(percent: Int) {
            ensureNotCancelled(isCancelled)
            val boundedPercent = percent.coerceIn(0, 100)
            if (boundedPercent > lastFilePercent) {
                lastFilePercent = boundedPercent
                val currentFileBytes = expectedSize / 100 * boundedPercent +
                    expectedSize % 100 * boundedPercent / 100
                val destinationRoot = when {
                    to === remote -> pair.remoteFolder
                    to === local -> pair.configuredLocalFolders.singleOrNull().orEmpty()
                    else -> ""
                }
                progress?.updateTransfer(
                    message,
                    destinationDirectoryPath(destinationRoot, destinationRel),
                    done,
                    total,
                    boundedPercent,
                    bytes + currentFileBytes
                )
            }
        }
        /** Produces percent for for the sync engine workflow. */
        fun percentFor(bytes: Long, start: Int, span: Int): Int =
            if (expectedSize <= 0L) start + span
            else start + ((bytes.coerceIn(0L, expectedSize).toDouble() / expectedSize) * span).toInt()

        try {
            ensureNotCancelled(isCancelled)
            downloadWithRecovery(from, sourceRel, source, progress) { received ->
                reportFileProgress(percentFor(received, 0, 50))
            }
            ensureNotCancelled(isCancelled)
            if (source.length() != expectedSize) {
                throw IOException(
                    "Downloaded size mismatch for '$sourceRel': expected $expectedSize bytes, received ${source.length()}"
                )
            }
            reportFileProgress(50)
            val expectedDigest = sha256(source, isCancelled)

            ensureNotCancelled(isCancelled)
            val existing = to.stat(destinationRel)
            if (existing?.isDirectory == true) throw IOException("Cannot replace directory with file: '$destinationRel'")
            val previousDigest = if (existing != null) {
                File.createTempFile("osync-previous", ".tmp", tempDir).also { backup ->
                    previous = backup
                    downloadWithRecovery(to, destinationRel, backup, progress, null)
                    if (backup.length() != existing.size) {
                        throw IOException("Could not safely preserve existing file '$destinationRel' before replacement")
                    }
                }.let { sha256(it, isCancelled) }
            } else {
                null
            }

            try {
                ensureNotCancelled(isCancelled)
                uploadWithRecovery(to, source, destinationRel, mtime, progress) { sent ->
                    reportFileProgress(percentFor(sent, 50, 50))
                }
                reportFileProgress(100)
                ensureNotCancelled(isCancelled)
                downloadWithRecovery(to, destinationRel, destination, progress, null)
                if (destination.length() != expectedSize ||
                    !expectedDigest.contentEquals(sha256(destination, isCancelled))
                ) {
                    throw IOException("SHA-256 integrity verification failed for '$destinationRel'")
                }
            } catch (failure: Exception) {
                val backup = previous
                if (backup != null && previousDigest != null && existing != null) {
                    try {
                        uploadWithRecovery(to, backup, destinationRel, existing.modifiedTime, progress, null)
                        downloadWithRecovery(to, destinationRel, destination, progress, null)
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

    private fun downloadWithRecovery(
        provider: StorageProvider,
        relPath: String,
        destination: File,
        progress: Progress?,
        onProgress: ((Long) -> Unit)?
    ) {
        remoteTransfer(provider, progress) {
            destination.delete()
            provider.download(relPath, destination, onProgress)
        }
    }

    private fun uploadWithRecovery(
        provider: StorageProvider,
        source: File,
        relPath: String,
        modifiedTime: Long,
        progress: Progress?,
        onProgress: ((Long) -> Unit)?
    ) {
        remoteTransfer(provider, progress) {
            provider.upload(source, relPath, modifiedTime, onProgress)
        }
    }

    private fun <T> remoteTransfer(provider: StorageProvider, progress: Progress?, operation: () -> T): T {
        if (provider !== remote) return operation()
        return RemoteTransferRecovery.run(
            reconnect = {
                remote.close()
                remote.connect()
            },
            operation = operation,
            onTimeout = { attempt, failure, willRetry ->
                val detail = failure.message ?: failure.javaClass.simpleName
                if (willRetry) {
                    progress?.warning(
                        "Remote transfer timed out on attempt $attempt/${RemoteTransferRecovery.MAX_ATTEMPTS}; " +
                            "restarting the remote connection before retrying: $detail"
                    )
                } else {
                    progress?.warning(
                        "Remote transfer failed after $attempt timeout attempts; aborting synchronization: $detail"
                    )
                }
            }
        )
    }

    private fun ensureNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw InterruptedException("Sync cancelled")
    }

    /** Provides the sha256 result required by the sync engine component. */
    private fun sha256(file: File, isCancelled: () -> Boolean = { false }): ByteArray = file.inputStream().buffered().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            ensureNotCancelled(isCancelled)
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
        src.size != dst.size || !dst.modifiedTimeHasTimeOfDay || timestampsDiffer(src.modifiedTime, dst.modifiedTime)

    /** Provides the same metadata result required by the sync engine component. */
    private fun sameMetadata(a: RemoteFile, b: RemoteFile): Boolean =
        a.size == b.size && a.modifiedTimeHasTimeOfDay && b.modifiedTimeHasTimeOfDay &&
            !timestampsDiffer(a.modifiedTime, b.modifiedTime)

    /** Provides the timestamps differ result required by the sync engine component. */
    private fun timestampsDiffer(a: Long, b: Long): Boolean =
        a > 0L && b > 0L && abs(a - b) > TOL

    private fun sameMinute(a: Long, b: Long): Boolean =
        a > 0L && b > 0L && a / MILLIS_PER_MINUTE == b / MILLIS_PER_MINUTE

    /** Provides the sig eq result required by the sync engine component. */
    private fun sigEq(f: RemoteFile, size: Long, mtime: Long): Boolean =
        f.size == size && f.modifiedTimeHasTimeOfDay && !timestampsDiffer(f.modifiedTime, mtime)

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
        private const val MILLIS_PER_MINUTE = 60_000L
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
