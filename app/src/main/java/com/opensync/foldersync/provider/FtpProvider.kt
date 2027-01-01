package com.opensync.foldersync.provider

import com.opensync.foldersync.util.PathUtil
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.time.Duration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern

internal fun <T> nonEmptyMlsdListing(files: Array<T>?): Array<T>? = files?.takeIf { it.isNotEmpty() }

/** FTP / FTPS backend built on Apache Commons Net. */
class FtpProvider(
    private val host: String,
    private val port: Int,
    private val username: String,
    private val password: String,
    private val rootPath: String,
    private val useTls: Boolean,
    private val passiveMode: Boolean,
    private val allowSelfSigned: Boolean,
    private val onActivityLog: (String) -> Unit = {}
) : StorageProvider {

    private var client: FTPClient? = null
    private var mlsdSupported: Boolean? = null

    /** Provides the client result required by the ftp provider component. */
    private fun client() = client ?: throw IOException("FTP not connected")
    /** Produces full for the ftp workflow. */
    private fun full(rel: String) = PathUtil.join(rootPath, rel)
    private fun logActivity(message: String) {
        runCatching {
            onActivityLog("${if (useTls) "FTPS" else "FTP"} $host:${if (port > 0) port else 21} $message")
        }
    }

    /** Validates that the configured storage provider can be reached and used. */
    override fun connect() {
        logActivity("connect requested root='$rootPath' passive=$passiveMode")
        try {
            val c = if (useTls) FTPSClient("TLS", false) else FTPClient()
            if (useTls && allowSelfSigned) {
                (c as FTPSClient).trustManager = TrustManagerUtils.getAcceptAllTrustManager()
            }
            c.connectTimeout = 20_000
            c.setDataTimeout(Duration.ofMillis(ProviderTimeouts.TRANSFER_TIMEOUT_MILLIS))
            c.connect(host, if (port > 0) port else 21)
            c.soTimeout = ProviderTimeouts.TRANSFER_TIMEOUT_MILLIS.toInt()
            if (!FTPReply.isPositiveCompletion(c.replyCode)) {
                c.disconnect()
                throw IOException("FTP connect failed: ${c.replyString}")
            }
            if (!c.login(username, password)) {
                c.disconnect()
                throw IOException("FTP login failed for user '$username'")
            }
            if (useTls) {
                val fs = c as FTPSClient
                fs.execPBSZ(0L)
                fs.execPROT("P")
            }
            c.setFileType(FTP.BINARY_FILE_TYPE)
            c.controlEncoding = "UTF-8"
            if (passiveMode) c.enterLocalPassiveMode() else c.enterLocalActiveMode()
            client = c
            mlsdSupported = null
            logActivity("connected reply=${c.replyCode} ${c.replyString}")
        } catch (e: Exception) {
            logActivity("connect failed: ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            throw e
        }
    }

    /** Lists the immediate children of the requested directory. */
    override fun listDir(relDir: String): List<RemoteFile> {
        val directory = full(relDir)
        val c = try {
            client()
        } catch (e: Exception) {
            logActivity("list failed path='$directory': ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            throw e
        }
        logActivity("directory listing requested path='$directory'")
        return try {
            val (files, usedMlsd) = if (mlsdSupported != false) {
                try {
                    logActivity("MLSD requested path='$directory'")
                    val mlsdFiles = nonEmptyMlsdListing(c.mlistDir(directory))
                        ?: throw IOException("FTP MLSD returned no listing")
                    mlsdSupported = true
                    mlsdFiles to true
                } catch (e: IOException) {
                    logActivity("MLSD failed path='$directory' reply=${c.replyCode} ${c.replyString} error=${e.message.orEmpty()}; falling back to LIST")
                    mlsdSupported = false
                    (c.listFiles(directory) ?: emptyArray()) to false
                }
            } else {
                logActivity("LIST requested path='$directory' (MLSD unavailable)")
                (c.listFiles(directory) ?: emptyArray()) to false
            }
            val visibleFiles = files.filter { it != null && it.name != "." && it.name != ".." }
            logActivity("directory listing completed command=${if (usedMlsd) "MLSD" else "LIST"} path='$directory' reply=${c.replyCode} ${c.replyString} entries=${visibleFiles.size}")
            visibleFiles.forEach { file ->
                logActivity("listing entry path='$directory' raw=${file.rawListing ?: file.name}")
            }
            visibleFiles.map { file ->
                val hasTimeOfDay = file.timestamp != null &&
                    FtpTimestampPrecision.hasTimeOfDay(file.rawListing, file.name, usedMlsd)
                RemoteFile(
                    relPath = PathUtil.childRel(relDir, file.name),
                    name = file.name,
                    isDirectory = file.isDirectory,
                    size = file.size,
                    modifiedTime = file.timestamp?.timeInMillis ?: 0L,
                    modifiedTimeHasTimeOfDay = hasTimeOfDay,
                    timestampDiagnostic = file.rawListing.takeUnless { hasTimeOfDay }
                )
            }
        } catch (e: Exception) {
            logActivity("directory listing failed path='$directory' reply=${c.replyCode} ${c.replyString} error=${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            throw e
        }
    }

    /** Returns metadata for the requested remote path, or null when it does not exist. */
    override fun stat(relPath: String): RemoteFile? {
        val parent = PathUtil.name(relPath).let { name ->
            listDir(parentOf(relPath)).firstOrNull { it.name == name }
        }
        return parent
    }

    /** Provides the parent of result required by the ftp provider component. */
    private fun parentOf(rel: String): String {
        val r = rel.trim('/')
        val i = r.lastIndexOf('/')
        return if (i < 0) "" else r.substring(0, i)
    }

    /** Creates the requested directory on the configured storage provider. */
    override fun makeDir(relDir: String) {
        val c = client()
        var acc = ""
        for (part in full(relDir).trim('/').split('/').filter { it.isNotEmpty() }) {
            acc += "/$part"
            // Ignore result: directory may already exist.
            c.makeDirectory(acc)
        }
    }

    /** Deletes the requested file through the configured storage provider. */
    override fun deleteFile(relPath: String) {
        client().deleteFile(full(relPath))
    }

    /** Deletes the requested directory through the configured storage provider. */
    override fun deleteDir(relDir: String) {
        client().removeDirectory(full(relDir))
    }

    /** Renames the selected item after validating the destination name. */
    override fun rename(fromRel: String, toRel: String) {
        makeDir(parentOf(toRel))
        if (!client().rename(full(fromRel), full(toRel))) {
            throw IOException("FTP rename failed: $fromRel -> $toRel (${client().replyString})")
        }
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File) {
        download(relPath, dest, null)
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        val input = client().retrieveFileStream(full(relPath))
            ?: throw IOException("FTP download failed: $relPath (${client().replyString})")
        input.use { stream ->
            FileOutputStream(dest).use { out -> stream.copyToWithProgress(out, onProgress) }
        }
        if (!client().completePendingCommand()) {
            throw IOException("FTP download failed: $relPath (${client().replyString})")
        }
    }

    /** Uploads the local source file to the requested remote path. */
    override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
        makeDir(parentOf(relPath))
        FileInputStream(src).reportingProgress(onProgress).use { input ->
            if (!client().storeFile(full(relPath), input)) {
                throw IOException("FTP upload failed: $relPath (${client().replyString})")
            }
        }
        if (mtime > 0) {
            runCatching { client().setModificationTime(full(relPath), gmt(mtime)) }
        }
    }

    /** Closes the current view and releases associated resources. */
    override fun close() {
        client?.let {
            logActivity("disconnect requested")
            runCatching { if (it.isConnected) it.logout() }
            runCatching { if (it.isConnected) it.disconnect() }
        }
        client = null
        mlsdSupported = null
    }

    /** Provides the gmt result required by the ftp provider component. */
    private fun gmt(millis: Long): String {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(millis))
    }
}

/** Detects whether the FTP listing actually carried a time of day, not just a calendar date. */
internal object FtpTimestampPrecision {
    private val listTime = Pattern.compile("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b")
    private val mlsdModify = Pattern.compile("(?i)(?:^|;)modify=\\d{14}(?:\\.\\d+)?(?:;|$)")

    fun hasTimeOfDay(rawListing: String?, name: String, usedMlsd: Boolean): Boolean {
        val listing = rawListing ?: return false
        val nameStart = listing.lastIndexOf(name).takeIf { it >= 0 } ?: listing.length
        val metadata = listing.substring(0, nameStart)
        return (if (usedMlsd) mlsdModify else listTime).matcher(metadata).find()
    }
}
