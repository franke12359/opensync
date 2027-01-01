package com.opensync.foldersync.provider

import java.io.Closeable
import java.io.File

/**
 * A file/directory on a storage target, addressed by a path relative to the
 * provider's configured root ('/'-separated, no leading slash).
 */
data class RemoteFile(
    val relPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedTime: Long,
    val modifiedTimeHasTimeOfDay: Boolean = true,
    val timestampDiagnostic: String? = null
)

/**
 * Uniform blocking interface over every storage backend. Implementations are used from
 * a background dispatcher by the sync engine, so methods may block on network/disk I/O.
 */
interface StorageProvider : Closeable {
    /** Stable identity of a destination directory, shared by providers targeting the same storage. */
    fun coordinationLocation(relDir: String): String? = null

    /** Establish the connection / validate the root. */
    fun connect()

    /** Immediate children of [relDir] (relative to root). */
    fun listDir(relDir: String): List<RemoteFile>

    /** Metadata for a single entry, or null if it does not exist. */
    fun stat(relPath: String): RemoteFile?

    /** Create [relDir] and any missing parents. */
    fun makeDir(relDir: String)

    /** Deletes the requested file through the configured storage provider. */
    fun deleteFile(relPath: String)

    /** Delete an (expected empty) directory. */
    fun deleteDir(relDir: String)

    /** Move/rename [fromRel] to [toRel] within this same provider. */
    fun rename(fromRel: String, toRel: String)

    /** Download the remote file at [relPath] into local [dest]. */
    fun download(relPath: String, dest: File)

    /** Download [relPath] and optionally report bytes received. */
    fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        download(relPath, dest)
        onProgress?.invoke(dest.length())
    }

    /**
     * Upload local [src] to [relPath], creating parent dirs; sets mtime when supported.
     * [onProgress], if given, hears how many bytes have been sent so far.
     */
    fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress? = null)

    /** Closes the current view and releases associated resources. */
    override fun close()
}

/** Network inactivity limit used by protocols with explicit socket transfer timeouts. */
internal object ProviderTimeouts {
    const val TRANSFER_TIMEOUT_MILLIS = 120_000L
}
