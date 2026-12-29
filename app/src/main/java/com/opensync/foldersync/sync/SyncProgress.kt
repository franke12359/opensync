package com.opensync.foldersync.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Snapshot of one in-flight backup for the live status UI. */
data class ActiveSync(
    val pairId: Long,
    val pairName: String,
    val message: String,
    val done: Int,
    val total: Int,
    val filePercent: Int? = null,
    val destinationDirectory: String? = null,
    val transferredBytes: Long = 0L
) {
    val indeterminate: Boolean get() = total <= 0
    val fraction: Float get() = if (total <= 0) 0f else {
        ((done + (filePercent ?: 0) / 100f) / total).coerceIn(0f, 1f)
    }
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
        _active.value = _active.value + (state.pairId to state)
    }

    /** Clears the value from the current state. */
    fun clear(pairId: Long) {
        _active.value = _active.value - pairId
    }
}
