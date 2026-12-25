package com.opensync.foldersync.provider

import com.opensync.foldersync.util.PathUtil
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale

/** Storage on the device's own filesystem (used for local↔local sync and both sides' staging). */
class LocalProvider(rootPath: String) : StorageProvider {

    private val root = File(PathUtil.normalize(rootPath))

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

    /** Rename selected local files to portable names without overwriting existing entries. */
    fun makeFileNamesPortable(relPaths: Collection<String>): Int {
        val renames = LinkedHashMap<String, String>()
        for (relPath in relPaths) {
            val oldName = PathUtil.name(relPath)
            val newName = PathUtil.portableFileName(oldName)
            if (newName == oldName) continue

            val source = fileFor(relPath)
            if (!source.isFile || Files.isSymbolicLink(source.toPath())) {
                throw IOException("Cannot safely rename local file: ${source.absolutePath}")
            }
            val parentRel = relPath.substringBeforeLast('/', "")
            renames[relPath] = PathUtil.childRel(parentRel, newName)
        }
        if (renames.isEmpty()) return 0

        val renameNames = renames.mapValues { PathUtil.name(it.value) }
        val parentDirs = renames.keys.map { it.substringBeforeLast('/', "") }.toSet()
        for (parentRel in parentDirs) {
            val parent = fileFor(parentRel)
            val children = parent.listFiles() ?: throw IOException("Cannot list directory: ${parent.absolutePath}")
            val finalNames = HashSet<String>()
            for (child in children) {
                val childRel = PathUtil.childRel(parentRel, child.name)
                val finalName = renameNames[childRel] ?: child.name
                if (!finalNames.add(finalName.lowercase(Locale.ROOT))) {
                    throw IOException("Portable filename collision in ${parent.absolutePath}: $finalName")
                }
            }
        }

        for ((fromRel, toRel) in renames) {
            val source = fileFor(fromRel)
            val target = fileFor(toRel)
            try {
                Files.move(source.toPath(), target.toPath())
            } catch (e: IOException) {
                throw IOException("Cannot rename local file to a portable name: ${source.absolutePath}", e)
            }
        }
        return renames.size
    }

    override fun connect() {
        if (!root.exists()) {
            if (!root.mkdirs() && !root.exists()) {
                throw IOException("Cannot access or create folder: ${root.absolutePath}")
            }
        }
        if (!root.isDirectory) throw IOException("Not a folder: ${root.absolutePath}")
    }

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

    override fun makeDir(relDir: String) {
        val d = fileFor(relDir)
        if (!d.exists() && !d.mkdirs() && !d.exists()) {
            throw IOException("Cannot create directory: ${d.absolutePath}")
        }
    }

    override fun deleteFile(relPath: String) {
        val f = fileFor(relPath)
        if (f.exists() && !f.delete()) throw IOException("Cannot delete file: ${f.absolutePath}")
    }

    override fun deleteDir(relDir: String) {
        val d = fileFor(relDir)
        if (d.exists() && !d.delete()) {
            // Ignore non-empty dirs; the engine deletes children first.
        }
    }

    override fun rename(fromRel: String, toRel: String) {
        val from = fileFor(fromRel)
        val to = fileFor(toRel)
        to.parentFile?.mkdirs()
        if (!from.renameTo(to)) {
            // Cross-mount rename can fail; fall back to copy + delete.
            if (from.isDirectory) {
                from.copyRecursively(to, overwrite = true)
                from.deleteRecursively()
            } else {
                from.copyTo(to, overwrite = true)
                from.delete()
            }
        }
    }

    override fun download(relPath: String, dest: File) {
        fileFor(relPath).copyTo(dest, overwrite = true)
    }

    override fun download(relPath: String, dest: File, onProgress: UploadProgress?) {
        fileFor(relPath).inputStream().use { input ->
            dest.outputStream().use { output -> input.copyToWithProgress(output, onProgress) }
        }
    }

    override fun upload(src: File, relPath: String, mtime: Long, onProgress: UploadProgress?) {
        val target = fileFor(relPath)
        target.parentFile?.mkdirs()
        if (onProgress == null) src.copyTo(target, overwrite = true)
        else src.inputStream().reportingProgress(onProgress).use { input -> target.outputStream().use { input.copyTo(it) } }
        if (mtime > 0) target.setLastModified(mtime)
    }

    override fun close() { /* nothing to release */ }
}
