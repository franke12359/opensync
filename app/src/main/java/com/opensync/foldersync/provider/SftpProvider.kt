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

    private fun channel() = channel ?: throw IOException("SFTP not connected")
    private fun full(rel: String) = PathUtil.join(rootPath, rel)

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

    override fun deleteFile(relPath: String) {
        channel().rm(full(relPath))
    }

    override fun deleteDir(relDir: String) {
        runCatching { channel().rmdir(full(relDir)) }
    }

    override fun rename(fromRel: String, toRel: String) {
        makeDir(parentOf(toRel))
        channel().rename(full(fromRel), full(toRel))
    }

    override fun download(relPath: String, dest: File) {
        channel().get(full(relPath), dest.absolutePath)
    }

    override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        if (onProgress == null) {
            download(relPath, dest)
            return
        }
        channel().get(full(relPath), dest.absolutePath, object : SftpProgressMonitor {
            private var received = 0L

            override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit

            override fun count(count: Long): Boolean {
                received += count
                onProgress(received)
                return true
            }

            override fun end() = Unit
        })
    }

    override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
        makeDir(parentOf(relPath))
        if (onProgress == null) channel().put(src.absolutePath, full(relPath))
        else src.inputStream().reportingProgress(onProgress).use { channel().put(it, full(relPath)) }
        if (mtime > 0) {
            runCatching { channel().setMtime(full(relPath), (mtime / 1000L).toInt()) }
        }
    }

    private fun parentOf(rel: String): String {
        val r = rel.trim('/')
        val i = r.lastIndexOf('/')
        return if (i < 0) "" else r.substring(0, i)
    }

    override fun close() {
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null
        session = null
    }

    private class PinnedHostKeyRepository(private val fingerprint: String) : HostKeyRepository {
        override fun check(host: String?, key: ByteArray?): Int =
            if (key != null && SftpHostKeyPin.matches(fingerprint, key)) {
                HostKeyRepository.OK
            } else {
                HostKeyRepository.CHANGED
            }

        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID(): String = "OpenSync pinned SSH host key"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }
}
