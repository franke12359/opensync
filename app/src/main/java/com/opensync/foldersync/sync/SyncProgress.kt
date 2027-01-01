package com.opensync.foldersync.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Snapshot of one in-flight synchronization for the live status UI. */
data class ActiveSync(
    val pairId: Long,
    val pairName: String,
    val message: String,
    val done: Int,
    val total: Int,
    val filePercent: Int? = null,
    val destinationDirectory: String? = null,
    val transferredBytes: Long = 0L,
    val isScheduled: Boolean = false,
    val logEntries: List<String> = emptyList()
) {
    val indeterminate: Boolean get() = total <= 0
    val fraction: Float get() = if (total <= 0) 0f else {
        ((done + (filePercent ?: 0) / 100f) / total).coerceIn(0f, 1f)
    }
}

internal fun recentSyncLogEntries(entries: List<String>, limit: Int = 3): List<String> =
    entries.takeLast(limit.coerceAtLeast(0))

/** Keeps the time and message while removing the pair name from a live sync log entry. */
internal fun liveSyncLogEntryText(entry: String): String {
    val firstSpace = entry.indexOf(' ')
    if (firstSpace < 0) return entry
    val secondSpace = entry.indexOf(' ', firstSpace + 1)
    if (secondSpace < 0) return entry.substring(firstSpace + 1)

    val time = entry.substring(firstSpace + 1, secondSpace)
    val contentStart = secondSpace + 1
    val namedPairPrefix = "Sync '"
    if (entry.startsWith(namedPairPrefix, contentStart)) {
        val pairNameEnd = entry.indexOf("': ", contentStart + namedPairPrefix.length)
        if (pairNameEnd >= 0) return "$time ${entry.substring(pairNameEnd + 3)}"
    }

    var fourthSpace = secondSpace
    repeat(2) {
        fourthSpace = entry.indexOf(' ', fourthSpace + 1)
        if (fourthSpace < 0) return entry.substring(firstSpace + 1)
    }
    return "$time ${entry.substring(fourthSpace + 1)}"
}

/** Formats cumulative transfer bytes using rounded binary megabytes or gigabytes. */
internal fun formatTransferredSize(bytes: Long): String {
    val safeBytes = bytes.coerceAtLeast(0L)
    val megabyte = 1024L * 1024L
    val gigabyte = megabyte * 1024L
    val unit = if (safeBytes >= gigabyte) gigabyte else megabyte
    val rounded = safeBytes / unit + if (safeBytes % unit >= unit / 2) 1 else 0
    return "$rounded ${if (unit == gigabyte) "GB" else "MB"}"
}

/** Combines the configured destination root with the directory containing the current file. */
internal fun destinationDirectoryPath(destinationRoot: String, destinationRelPath: String): String {
    val root = destinationRoot.trimEnd('/')
    val relativeDirectory = destinationRelPath.substringBeforeLast('/', "")
    return when {
        relativeDirectory.isBlank() -> root.ifBlank { "/" }
        root.isBlank() -> "/$relativeDirectory"
        else -> "$root/$relativeDirectory"
    }
}

/**
 * Process-global registry of currently running syncs. Workers push updates here as files
 * transfer; the UI observes [active] to show progress and the current file.
 */
object SyncProgressBus {
    private val _active = MutableStateFlow<Map<Long, ActiveSync>>(emptyMap())
    val active: StateFlow<Map<Long, ActiveSync>> = _active.asStateFlow()

    /** Updates the value and publishes the resulting state. */
    fun update(state: ActiveSync) {
        _active.update { active ->
            val logEntries = active[state.pairId]?.logEntries ?: state.logEntries
            active + (state.pairId to state.copy(logEntries = logEntries))
        }
    }

    /** Starts a new run with its initial protocol entries. */
    fun start(state: ActiveSync) {
        _active.update { active -> active + (state.pairId to state) }
    }

    /** Adds a protocol entry to the live snapshot while retaining only the newest three entries. */
    fun appendLog(pairId: Long, entry: String) {
        _active.update { active ->
            val current = active[pairId] ?: return@update active
            active + (pairId to current.copy(
                logEntries = recentSyncLogEntries(current.logEntries + entry)
            ))
        }
    }

    /** Clears the value from the current state. */
    fun clear(pairId: Long) {
        _active.value = _active.value - pairId
    }
}
