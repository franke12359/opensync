package com.opensync.foldersync.provider

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.opensync.foldersync.util.PathUtil
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.Security
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * SMB2 / SMB3 backend (Windows shares, NAS, domain servers) built on SMBJ.
 *
 * The provider connects at the **server** level, then resolves each provider-relative path so
 * its first segment is the SMB share and the rest is the path inside it. A base/root path of
 * `/<Share>/…` pins that share; a **blank / `/`** root lists **all shares** on the server
 * (enumerated over SRVSVC), so you can browse a server without knowing its share names.
 * Authentication supports a Windows [domain] (NTLM).
 */
class SmbProvider(
    private val host: String,
    private val port: Int,
    private val domain: String,
    private val username: String,
    private val password: String,
    rootPath: String,
    private val onActivityLog: (String) -> Unit = {}
) : StorageProvider {

    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private val shareCache = HashMap<String, DiskShare>()

    /** Fixed prefix (may be empty): '/'-separated, first segment is a pinned share if present. */
    private val root: String = PathUtil.normalize(rootPath).trim('/')

    /** Provides the require session result required by the smb provider component. */
    private fun requireSession(): Session = session ?: throw IOException("SMB not connected")

    private fun logActivity(message: String) {
        runCatching { onActivityLog("SMB $host:${if (port > 0) port else 445} $message") }
    }

    /** Provides the with reconnect result required by the smb provider component. */
    private fun <T> withReconnect(retryTransportFailure: Boolean = true, action: () -> T): T {
        if (connection?.isConnected != true || session == null) {
            close()
            connect()
        }
        return SmbConnectionRecovery.execute(
            retryTransportFailure = retryTransportFailure,
            resetConnection = { close() },
            reconnect = { connect() },
            action = action
        )
    }

    /** Split a provider-relative path into (share or null for server-root, backslash in-share path). */
    private fun resolve(rel: String): Pair<String?, String> {
        val combined = if (root.isEmpty()) rel else "$root/$rel"
        val segments = combined.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null to ""
        return segments.first() to segments.drop(1).joinToString("\\")
    }

    /** Provides the disk share result required by the smb provider component. */
    private fun diskShare(name: String): DiskShare = shareCache.getOrPut(name) {
        (requireSession().connectShare(name) as? DiskShare)
            ?: throw IOException("'$name' is not a disk share")
    }

    /** Reports whether open sync temp holds in the current context. */
    private fun isOpenSyncTemp(name: String): Boolean =
        name.startsWith(".opensync-") && name.endsWith(".tmp")

    /** Provides the parent of result required by the smb provider component. */
    private fun parentOf(rel: String): String {
        val r = rel.trim('/')
        val i = r.lastIndexOf('/')
        return if (i < 0) "" else r.substring(0, i)
    }

    /** Validates that the configured storage provider can be reached and used. */
    override fun connect() {
        if (connection?.isConnected == true && session != null) return
        close()
        logActivity("connect requested root='$root'")
        try {
            ensureFullBouncyCastle()
            val config = SmbConfig.builder()
                .withTimeout(30, TimeUnit.SECONDS)
                .build()
            val c = SMBClient(config)

            // Accept "server", "server.domain", or accidental UNC input like "\\server\share".
            val cleanHost = host.trim().trim('\\', '/').substringBefore('\\').substringBefore('/')
            val candidates = LinkedHashSet<String>().apply {
                // AVM is migrating the local FRITZ!Box name from fritz.box to fritzbox.local.
                // Keep the legacy name as a fallback for older routers / local DNS setups.
                when (cleanHost.lowercase()) {
                    "fritz.box" -> {
                        add("fritzbox.local")
                        add("fritz.box")
                    }
                    else -> if (cleanHost.isNotEmpty()) add(cleanHost)
                }
                // Windows resolves short names via the domain suffix; Android doesn't, so try the FQDN.
                if (!cleanHost.contains('.') && domain.isNotBlank()) add("$cleanHost.$domain")
            }
            val effectivePort = if (port > 0) port else 445

            var established: Connection? = null
            var lastError: Exception? = null
            for (candidate in candidates) {
                logActivity("connection attempt host='$candidate' port=$effectivePort")
                try {
                    established = c.connect(candidate, effectivePort)
                    logActivity("transport connected host='$candidate' port=$effectivePort")
                    break
                } catch (e: Exception) {
                    lastError = e
                    logActivity("connection failed host='$candidate': ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
                }
            }
            if (established == null) {
                runCatching { c.close() }
                throw IOException(
                    "Can't reach SMB server '$cleanHost'. Use its full DNS name " +
                        "(e.g. $cleanHost.your-domain) or its IP address. (${lastError?.message})"
                )
            }

            try {
                logActivity("authentication requested host='$cleanHost' anonymous=${username.isBlank()}")
                val auth = if (username.isBlank()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(username, password.toCharArray(), domain)
                }
                val authenticatedSession = established.authenticate(auth)
                client = c
                connection = established
                session = authenticatedSession
                logActivity("connected and authenticated host='$cleanHost'")
            } catch (e: Exception) {
                logActivity("authentication failed host='$cleanHost': ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
                runCatching { established.close(true) }
                runCatching { c.close() }
                throw e
            }
        } catch (e: Exception) {
            logActivity("connect failed: ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            throw e
        }
    }

    /** Disk share names available on the server (excludes IPC$ / printer shares). */
    private fun listShares(): List<String> {
        val transport = SMBTransportFactories.SRVSVC.getTransport(requireSession())
        val service = ServerService(transport)
        return service.shares1
            .filter { (it.type and 0xFF) == 0 }      // STYPE_DISKTREE
            .mapNotNull { it.netName }
            .filter { it.isNotEmpty() }
    }

    /** Lists the immediate children of the requested directory. */
    override fun listDir(relDir: String): List<RemoteFile> = withReconnect {
        val (share, inPath) = resolve(relDir)
        if (share == null) {
            return@withReconnect listShares().map { name ->
                RemoteFile(PathUtil.childRel(relDir, name), name, isDirectory = true, size = 0L, modifiedTime = 0L)
            }
        }
        diskShare(share).list(inPath)
            .filter { it.fileName != "." && it.fileName != ".." }
            // Reserved staging namespace. A process killed during upload may leave a temporary
            // file behind; never expose it as user data to the sync scanner.
            .filterNot { isOpenSyncTemp(it.fileName) }
            .map { info ->
                val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                RemoteFile(
                    relPath = PathUtil.childRel(relDir, info.fileName),
                    name = info.fileName,
                    isDirectory = isDir,
                    size = if (isDir) 0L else info.endOfFile,
                    modifiedTime = info.lastWriteTime.toEpoch(TimeUnit.MILLISECONDS)
                )
            }
    }

    /** Returns metadata for the requested remote path, or null when it does not exist. */
    override fun stat(relPath: String): RemoteFile? = withReconnect {
        val (share, inPath) = resolve(relPath)
        if (share == null) return@withReconnect RemoteFile(relPath, "", isDirectory = true, size = 0L, modifiedTime = 0L)
        if (inPath.isEmpty()) return@withReconnect RemoteFile(relPath, share, isDirectory = true, size = 0L, modifiedTime = 0L)
        try {
            val info = diskShare(share).getFileInformation(inPath)
            val std = info.standardInformation
            RemoteFile(
                relPath = relPath,
                name = PathUtil.name(relPath),
                isDirectory = std.isDirectory,
                size = if (std.isDirectory) 0L else std.endOfFile,
                modifiedTime = info.basicInformation.lastWriteTime.toEpoch(TimeUnit.MILLISECONDS)
            )
        } catch (e: SMBApiException) {
            // A missing path is the only SMB failure that means "does not exist".
            // Access denied, network errors, sharing violations, etc. must abort the scan;
            // treating them as null could make SyncEngine overwrite or delete the wrong data.
            if (e.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND ||
                e.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND
            ) {
                null
            } else {
                throw e
            }
        }
    }

    /** Creates the requested directory on the configured storage provider. */
    override fun makeDir(relDir: String) = withReconnect {
        val (share, inPath) = resolve(relDir)
        if (share == null || inPath.isEmpty()) return@withReconnect  // can't create shares
        val sh = diskShare(share)
        var acc = ""
        for (segment in inPath.split('\\').filter { it.isNotEmpty() }) {
            acc = if (acc.isEmpty()) segment else "$acc\\$segment"
            if (!sh.folderExists(acc)) sh.mkdir(acc)
        }
    }

    /** Deletes the requested file through the configured storage provider. */
    override fun deleteFile(relPath: String) = withReconnect(retryTransportFailure = false) {
        val (share, inPath) = resolve(relPath)
        if (share == null) throw IOException("Cannot delete at the server root")
        diskShare(share).rm(inPath)
    }

    /** Deletes the requested directory through the configured storage provider. */
    override fun deleteDir(relDir: String) = withReconnect(retryTransportFailure = false) {
        val (share, inPath) = resolve(relDir)
        if (share == null || inPath.isEmpty()) return@withReconnect
        diskShare(share).rmdir(inPath, false)
    }

    /** Renames the selected item after validating the destination name. */
    override fun rename(fromRel: String, toRel: String) = withReconnect(retryTransportFailure = false) {
        val (fromShare, inFrom) = resolve(fromRel)
        val (toShare, inTo) = resolve(toRel)
        if (fromShare == null || toShare == null) throw IOException("Cannot move items at the server root")
        if (fromShare != toShare) throw IOException("Moving between shares isn't supported; copy instead")
        makeDir(parentOf(toRel))
        val entry = diskShare(fromShare).open(
            inFrom,
            setOf(AccessMask.MAXIMUM_ALLOWED),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null
        )
        try {
            entry.rename(inTo)
        } finally {
            entry.close()
        }
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File) = download(relPath, dest, null)

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        withReconnect {
            val (share, inPath) = resolve(relPath)
            if (share == null) throw IOException("Not a file: $relPath")
            val f = diskShare(share).openFile(
                inPath,
                setOf(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            try {
                f.inputStream.use { input ->
                    dest.outputStream().use { out -> input.copyToWithProgress(out, onProgress) }
                }
            } finally {
                f.close()
            }
        }
    }

    /** Uploads the local source file to the requested remote path. */
    override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) =
        withReconnect { uploadOnce(src, relPath, mtime, onProgress) }

    /** Provides the upload once result required by the smb provider component. */
    private fun uploadOnce(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
        val (shareName, targetPath) = resolve(relPath)
        if (shareName == null || targetPath.isEmpty()) throw IOException("Cannot write at the server root")
        makeDir(parentOf(relPath))

        val share = diskShare(shareName)
        // Stage in the same directory/share so the final rename stays on one filesystem
        // and is atomic from the point of view of other SMB clients.
        val parent = targetPath.substringBeforeLast('\\', "")
        val tempName = ".opensync-${UUID.randomUUID()}.tmp"
        val tempPath = if (parent.isEmpty()) tempName else "$parent\\$tempName"
        val expectedSize = src.length()
        var published = false

        try {
            val file = share.openFile(
                tempPath,
                setOf(AccessMask.GENERIC_WRITE),
                setOf(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_CREATE,
                null
            )
            try {
                val written = src.inputStream().reportingProgress(onProgress).use { input ->
                    file.outputStream.use { output -> input.copyTo(output) }
                }
                if (written != expectedSize) {
                    throw IOException("SMB upload size mismatch for '$relPath': expected $expectedSize bytes, wrote $written")
                }
            } finally {
                file.close()
            }

            // Confirm the server has the complete staged file before making it visible
            // under the final name. This catches short writes and server-side truncation.
            val staged = share.getFileInformation(tempPath).standardInformation
            if (staged.endOfFile != expectedSize) {
                throw IOException("SMB server stored ${staged.endOfFile} of $expectedSize bytes for '$relPath'")
            }

            // Preserve source mtime when the server supports setting basic file information.
            if (mtime > 0L) {
                share.setFileInformation(
                    tempPath,
                    FileBasicInformation(
                        FileBasicInformation.DONT_SET,
                        FileBasicInformation.DONT_SET,
                        FileTime.ofEpochMillis(mtime),
                        FileBasicInformation.DONT_SET,
                        FileAttributes.FILE_ATTRIBUTE_NORMAL.value
                    )
                )
            }

            val stagedHandle = share.open(
                tempPath,
                setOf(AccessMask.MAXIMUM_ALLOWED),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            try {
                // replaceIfExist=true publishes the complete file in one rename operation.
                stagedHandle.rename(targetPath, true)
                published = true
            } finally {
                stagedHandle.close()
            }
        } finally {
            if (!published) {
                // Best-effort cleanup; preserve the original upload/rename exception.
                runCatching { share.rm(tempPath) }
            }
        }
    }

    /** Closes the current view and releases associated resources. */
    override fun close() {
        val activeConnection = connection
        if (activeConnection?.isConnected == true) {
            shareCache.values.forEach { runCatching { it.close() } }
            runCatching { session?.close() }
            runCatching { activeConnection.close() }
        } else {
            runCatching { activeConnection?.close(true) }
        }
        shareCache.clear()
        runCatching { client?.close() }
        session = null; connection = null; client = null
    }

    companion object {
        @Volatile
        private var cryptoReady = false

        /**
         * Android ships a stripped-down "BC" provider that lacks AES-CMAC (needed for SMB 3.x
         * signing). Replace it once with the full BouncyCastle provider so JCE can find it.
         */
        private fun ensureFullBouncyCastle() {
            if (cryptoReady) return
            synchronized(SmbProvider::class.java) {
                if (cryptoReady) return
                runCatching {
                    Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
                    Security.addProvider(BouncyCastleProvider())
                }
                cryptoReady = true
            }
        }
    }
}

internal object SmbConnectionRecovery {
    /** Produces execute for the smb workflow. */
    fun <T> execute(
        retryTransportFailure: Boolean,
        resetConnection: () -> Unit,
        reconnect: () -> Unit,
        action: () -> T
    ): T {
        try {
            return action()
        } catch (e: Exception) {
            if (!e.isTransportInterruption()) throw e
            resetConnection()
            if (!retryTransportFailure) throw e
            reconnect()
            try {
                return action()
            } catch (retryError: Exception) {
                if (retryError.isTransportInterruption()) resetConnection()
                throw retryError
            }
        }
    }

    /** Reports whether transport interruption holds in the current context. */
    private fun Throwable.isTransportInterruption(): Boolean {
        var cause: Throwable? = this
        while (cause != null) {
            if (cause is TransportException || cause is SocketException || cause is SocketTimeoutException ||
                cause is EOFException || cause is TimeoutException
            ) {
                return true
            }
            if (cause is SMBApiException) return false
            cause = cause.cause
        }
        return false
    }
}
