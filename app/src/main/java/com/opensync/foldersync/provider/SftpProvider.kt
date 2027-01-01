package com.opensync.foldersync.provider

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UserInfo
import com.opensync.foldersync.util.PathUtil
import java.io.File
import java.io.IOException
import java.util.Properties

/** SFTP (SSH file transfer) backend built on the maintained JSch fork. */
class SftpProvider(
    private val host: String,
    private val port: Int,
    private val username: String,
    private val password: String,
    private val rootPath: String,
    private val hostKeyFingerprint: String = ""
) : StorageProvider {

    private var session: Session? = null
    private var channel: ChannelSftp? = null

    /** Provides the channel result required by the sftp provider component. */
    private fun channel() = channel ?: throw IOException("SFTP not connected")
    /** Produces full for the sftp workflow. */
    private fun full(rel: String) = PathUtil.join(rootPath, rel)

    /** Validates that the configured storage provider can be reached and used. */
    override fun connect() {
        val pin = SftpHostKeyPin.normalize(hostKeyFingerprint)
            ?: throw IOException("A valid SHA256 SSH host-key fingerprint is required")
        val jsch = JSch()
        jsch.hostKeyRepository = PinnedHostKeyRepository(pin)
        val s = jsch.getSession(username, host, if (port > 0) port else 22)
        s.setPassword(password)
        s.setConfig(Properties().apply {
            put("StrictHostKeyChecking", "yes")
            put("PreferredAuthentications", "password,keyboard-interactive")
        })
        s.setTimeout(ProviderTimeouts.TRANSFER_TIMEOUT_MILLIS.toInt())
        var ch: ChannelSftp? = null
        try {
            s.connect(20_000)
            ch = s.openChannel("sftp") as ChannelSftp
            ch.connect(20_000)
            session = s
            channel = ch
        } catch (e: Exception) {
            runCatching { ch?.disconnect() }
            runCatching { s.disconnect() }
            throw e
        }
    }

    /** Lists the immediate children of the requested directory. */
    override fun listDir(relDir: String): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        val entries = channel().ls(full(relDir))
        for (obj in entries) {
            val e = obj as ChannelSftp.LsEntry
            if (e.filename == "." || e.filename == "..") continue
            val attrs = e.attrs
            out += RemoteFile(
                relPath = PathUtil.childRel(relDir, e.filename),
                name = e.filename,
                isDirectory = attrs.isDir,
                size = attrs.size,
                modifiedTime = attrs.mTime.toLong() * 1000L
            )
        }
        return out
    }

    /** Returns metadata for the requested remote path, or null when it does not exist. */
    override fun stat(relPath: String): RemoteFile? {
        return try {
            val a = channel().stat(full(relPath))
            RemoteFile(
                relPath = relPath,
                name = PathUtil.name(relPath),
                isDirectory = a.isDir,
                size = a.size,
                modifiedTime = a.mTime.toLong() * 1000L
            )
        } catch (e: SftpException) {
            null
        }
    }

    /** Creates the requested directory on the configured storage provider. */
    override fun makeDir(relDir: String) {
        val c = channel()
        var acc = ""
        for (part in full(relDir).trim('/').split('/').filter { it.isNotEmpty() }) {
            acc += "/$part"
            try {
                c.mkdir(acc)
            } catch (e: SftpException) {
                // Directory already exists — continue.
            }
        }
    }

    /** Deletes the requested file through the configured storage provider. */
    override fun deleteFile(relPath: String) {
        channel().rm(full(relPath))
    }

    /** Deletes the requested directory through the configured storage provider. */
    override fun deleteDir(relDir: String) {
        runCatching { channel().rmdir(full(relDir)) }
    }

    /** Renames the selected item after validating the destination name. */
    override fun rename(fromRel: String, toRel: String) {
        makeDir(parentOf(toRel))
        channel().rename(full(fromRel), full(toRel))
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File) {
        channel().get(full(relPath), dest.absolutePath)
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        if (onProgress == null) {
            download(relPath, dest)
            return
        }
        channel().get(full(relPath), dest.absolutePath, object : SftpProgressMonitor {
            private var received = 0L

            /** Initializes the component and its required state. */
            override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit

            /** Provides the count result required by the sftp provider component. */
            override fun count(count: Long): Boolean {
                received += count
                onProgress(received)
                return true
            }

            /** Provides the end result required by the sftp provider component. */
            override fun end() = Unit
        })
    }

    /** Uploads the local source file to the requested remote path. */
    override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
        makeDir(parentOf(relPath))
        if (onProgress == null) channel().put(src.absolutePath, full(relPath))
        else src.inputStream().reportingProgress(onProgress).use { channel().put(it, full(relPath)) }
        if (mtime > 0) {
            runCatching { channel().setMtime(full(relPath), (mtime / 1000L).toInt()) }
        }
    }

    /** Provides the parent of result required by the sftp provider component. */
    private fun parentOf(rel: String): String {
        val r = rel.trim('/')
        val i = r.lastIndexOf('/')
        return if (i < 0) "" else r.substring(0, i)
    }

    /** Closes the current view and releases associated resources. */
    override fun close() {
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null
        session = null
    }

    private class PinnedHostKeyRepository(private val fingerprint: String) : HostKeyRepository {
        /** Checks the current value before the operation continues. */
        override fun check(host: String?, key: ByteArray?): Int =
            if (key != null && SftpHostKeyPin.matches(fingerprint, key)) {
                HostKeyRepository.OK
            } else {
                HostKeyRepository.CHANGED
            }

        /** Adds the value to the current configuration. */
        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        /** Removes the current value from the current state. */
        override fun remove(host: String?, type: String?) = Unit
        /** Removes the current value from the current state. */
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        /** Returns known hosts repository id from the current data source. */
        override fun getKnownHostsRepositoryID(): String = "OpenSync pinned SSH host key"
        /** Returns host key from the current data source. */
        override fun getHostKey(): Array<HostKey> = emptyArray()
        /** Returns host key from the current data source. */
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}
