package com.opensync.foldersync.provider

import com.opensync.foldersync.util.PathUtil
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Storage on the device's own filesystem (used for local↔local sync and both sides' staging). */
class LocalProvider(rootPath: String) : StorageProvider {

    private val root = File(PathUtil.normalize(rootPath))

    override fun coordinationLocation(relDir: String): String =
        "local:${fileFor(relDir).canonicalPath}"

    /** Exposes the concrete [File] for a relative path so the engine can copy locally without a temp file. */
    fun fileFor(relPath: String): File {
        val normalized = PathUtil.normalize(relPath)
        if (normalized.isEmpty()) return root
        if (normalized.startsWith("/") || normalized.split('/').any {
                it.isEmpty() || it == "." || it == ".." || it.contains('\u0000')
            }
        ) {
            throw IOException("Path must stay relative to the configured folder")
        }

        val file = File(root, normalized)
        if (!file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) {
            throw IOException("Path escapes the configured folder")
        }
        return file
    }


    /** Validates that the configured storage provider can be reached and used. */
    override fun connect() {
        if (!root.exists()) {
            if (!root.mkdirs() && !root.exists()) {
                throw IOException("Cannot access or create folder: ${root.absolutePath}")
            }
        }
        if (!root.isDirectory) throw IOException("Not a folder: ${root.absolutePath}")
    }

    /** Lists the immediate children of the requested directory. */
    override fun listDir(relDir: String): List<RemoteFile> {
        val dir = fileFor(relDir)
        if (!dir.isDirectory) throw IOException("Cannot list directory: ${dir.absolutePath}")
        val children = dir.listFiles() ?: throw IOException("Cannot list directory: ${dir.absolutePath}")
        return children.map {
            RemoteFile(
                relPath = PathUtil.childRel(relDir, it.name),
                name = it.name,
                isDirectory = it.isDirectory,
                size = if (it.isDirectory) 0 else it.length(),
                modifiedTime = it.lastModified()
            )
        }
    }

    /** Returns metadata for the requested remote path, or null when it does not exist. */
    override fun stat(relPath: String): RemoteFile? {
        val f = fileFor(relPath)
        if (!f.exists()) return null
        return RemoteFile(
            relPath = relPath,
            name = f.name,
            isDirectory = f.isDirectory,
            size = if (f.isDirectory) 0 else f.length(),
            modifiedTime = f.lastModified()
        )
    }

    /** Creates the requested directory on the configured storage provider. */
    override fun makeDir(relDir: String) {
        val d = fileFor(relDir)
        if (!d.exists() && !d.mkdirs() && !d.exists()) {
            throw IOException("Cannot create directory: ${d.absolutePath}")
        }
    }

    /** Deletes the requested file through the configured storage provider. */
    override fun deleteFile(relPath: String) {
        val f = fileFor(relPath)
        if (f.exists() && !f.delete()) throw IOException("Cannot delete file: ${f.absolutePath}")
    }

    /** Deletes the requested directory through the configured storage provider. */
    override fun deleteDir(relDir: String) {
        val d = fileFor(relDir)
        if (d.exists() && !d.delete()) {
            // Ignore non-empty dirs; the engine deletes children first.
        }
    }

    /** Renames the selected item after validating the destination name. */
    override fun rename(fromRel: String, toRel: String) {
        val from = fileFor(fromRel)
        val to = fileFor(toRel)
        to.parentFile?.mkdirs()
        Files.move(from.toPath(), to.toPath())
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File) {
        fileFor(relPath).copyTo(dest, overwrite = true)
    }

    /** Downloads the requested remote file to a local destination. */
    override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        fileFor(relPath).inputStream().use { input ->
            dest.outputStream().use { output -> input.copyToWithProgress(output, onProgress) }
        }
    }

    /** Uploads the local source file to the requested remote path. */
    override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
        val target = fileFor(relPath)
        target.parentFile?.mkdirs()
        if (onProgress == null) src.copyTo(target, overwrite = true)
        else src.inputStream().reportingProgress(onProgress).use { input -> target.outputStream().use { input.copyTo(it) } }
        if (mtime > 0) target.setLastModified(mtime)
    }

    /** Closes the current view and releases associated resources. */
    override fun close() { /* nothing to release */ }
}
