package com.opensync.foldersync.util

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * Helpers for manipulating '/'-separated paths used throughout the sync engine.
 * All relative paths use forward slashes and have no leading/trailing slash.
 */
object PathUtil {

    /** Provides the normalize result required by the path util component. */
    fun normalize(path: String): String {
        var p = path.replace('\\', '/')
        while (p.contains("//")) p = p.replace("//", "/")
        if (p.length > 1 && p.endsWith("/")) p = p.dropLast(1)
        return p
    }

    /** Join a provider root with a relative path. */
    fun join(base: String, rel: String): String {
        val b = normalize(base)
        val r = normalize(rel.trim('/'))
        if (r.isEmpty() || r == ".") return b
        return normalize("$b/$r")
    }

    /** Join a base URL with a relative path (does not touch the scheme). */
    fun joinUrl(base: String, rel: String): String {
        val b = base.trimEnd('/')
        val r = rel.trim('/')
        return if (r.isEmpty()) b else "$b/$r"
    }

    /** Provides the child rel result required by the path util component. */
    fun childRel(parentRel: String, name: String): String {
        val p = parentRel.trim('/')
        return if (p.isEmpty()) name else "$p/$name"
    }

    /** Provides the name result required by the path util component. */
    fun name(rel: String): String {
        val r = rel.trim('/')
        val i = r.lastIndexOf('/')
        return if (i < 0) r else r.substring(i + 1)
    }

    /** Convert a source filename into a portable destination name without changing the source. */
    fun portableFileName(name: String): String {
        val normalized = Normalizer.normalize(name, Normalizer.Form.NFC)
        val sanitized = sanitizeFileName(normalized)
        return fitPortableFileName(name, sanitized)
    }

    /** Shortens a filename when needed while retaining a hash of the original source name. */
    fun shortenFileName(name: String): String = fitPortableFileName(name, name)

    /** Adds a timestamp suffix before the extension and keeps the component within 255 UTF-8 bytes. */
    fun versionedFileName(name: String, timestamp: String): String {
        val (base, extension) = splitExtension(name)
        val suffix = " ($timestamp)"
        val suffixBytes = suffix.toByteArray(StandardCharsets.UTF_8).size
        val safeExtension = takeUtf8Prefix(extension, (MAX_FILE_NAME_BYTES - suffixBytes).coerceAtLeast(0))
        val baseBudget = (MAX_FILE_NAME_BYTES - suffixBytes - utf8Size(safeExtension)).coerceAtLeast(0)
        return takeUtf8Prefix(base, baseBudget) + suffix + safeExtension
    }

    private fun sanitizeFileName(name: String): String {
        val result = StringBuilder()
        var index = 0
        while (index < name.length) {
            val codePoint = name.codePointAt(index)
            index += Character.charCount(codePoint)
            when (codePoint) {
                '*'.code -> result.append('_')
                '?'.code -> result.append('_')
                '"'.code -> result.append('\'')
                '<'.code -> result.append('(')
                '>'.code -> result.append(')')
                '|'.code -> result.append('_')
                ':'.code -> result.append('-')
                else -> when {
                    isWhitespace(codePoint) -> result.append('_')
                    Character.getType(codePoint) == Character.CONTROL.toInt() -> Unit
                    else -> result.appendCodePoint(codePoint)
                }
            }
        }

        var sanitized = result.toString()
            .replace("Ä", "Ae")
            .replace("Ö", "Oe")
            .replace("Ü", "Ue")
            .replace("Æ", "Ae")
            .replace("Ø", "Oe")
            .replace("Å", "Aa")
            .replace("ä", "ae")
            .replace("ö", "oe")
            .replace("ü", "ue")
            .replace("æ", "ae")
            .replace("ø", "oe")
            .replace("å", "aa")
            .replace("ẞ", "SS")
            .replace("ß", "ss")

        while (sanitized.endsWith('.')) sanitized = sanitized.dropLast(1) + "_"
        val deviceName = sanitized.substringBefore('.').uppercase(Locale.ROOT)
        if (deviceName in RESERVED_DEVICE_NAMES) sanitized = "_$sanitized"
        return sanitized
    }

    private fun isWhitespace(codePoint: Int): Boolean =
        Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0x0085

    private fun fitPortableFileName(sourceName: String, destinationName: String): String {
        val sourceIsLong = sourceName.codePointCount(0, sourceName.length) > MAX_SOURCE_NAME_CHARACTERS
        val needsHash = sourceName != destinationName || sourceIsLong ||
            utf8Size(destinationName) > MAX_PORTABLE_FILE_NAME_BYTES
        if (!needsHash) return destinationName

        val nameToHash = if (sourceIsLong) {
            takeFilenameCodePointPrefix(destinationName, MAX_SOURCE_NAME_CHARACTERS)
        } else {
            destinationName
        }
        val (base, extension) = splitExtension(nameToHash)
        val marker = "~${sourceNameHash(sourceName)}"
        val safeExtension = takeUtf8Prefix(
            extension,
            (MAX_PORTABLE_FILE_NAME_BYTES - utf8Size(marker) - 1).coerceAtLeast(0)
        )
        val prefixBudget = (MAX_PORTABLE_FILE_NAME_BYTES - utf8Size(marker) - utf8Size(safeExtension)).coerceAtLeast(0)
        return takeUtf8Prefix(base, prefixBudget) + marker + safeExtension
    }

    private fun sourceNameHash(name: String): String = MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(StandardCharsets.UTF_8))
        .take(HASH_BYTES)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun splitExtension(name: String): Pair<String, String> {
        val extensionStart = name.lastIndexOf('.').takeIf { it > 0 && it < name.lastIndex }
        return if (extensionStart == null) name to "" else name.substring(0, extensionStart) to name.substring(extensionStart)
    }

    private fun takeFilenameCodePointPrefix(name: String, maxCodePoints: Int): String {
        val (base, extension) = splitExtension(name)
        val extensionLength = extension.codePointCount(0, extension.length)
        val safeMax = maxCodePoints.coerceAtLeast(1)
        if (extensionLength >= safeMax) return takeCodePointPrefix(name, safeMax)
        return takeCodePointPrefix(base, safeMax - extensionLength) + extension
    }

    private fun takeCodePointPrefix(value: String, maxCodePoints: Int): String {
        val end = value.offsetByCodePoints(0, maxCodePoints.coerceIn(0, value.codePointCount(0, value.length)))
        return value.substring(0, end)
    }

    /** Returns the longest prefix that fits the UTF-8 byte limit without splitting a code point. */
    private fun takeUtf8Prefix(value: String, maxBytes: Int): String {
        var index = 0
        var bytes = 0
        while (index < value.length) {
            val next = index + Character.charCount(value.codePointAt(index))
            val codePointBytes = value.substring(index, next).toByteArray(StandardCharsets.UTF_8).size
            if (bytes + codePointBytes > maxBytes) break
            bytes += codePointBytes
            index = next
        }
        return value.substring(0, index)
    }

    private fun utf8Size(value: String): Int = value.toByteArray(StandardCharsets.UTF_8).size

    private const val MAX_SOURCE_NAME_CHARACTERS = 217
    private const val MAX_PORTABLE_FILE_NAME_BYTES = 231
    private const val MAX_FILE_NAME_BYTES = 255
    private const val HASH_BYTES = 8
    private val RESERVED_DEVICE_NAMES = buildSet {
        addAll(listOf("CON", "AUX", "PRN", "NUL"))
        (1..9).forEach { number ->
            add("COM$number")
            add("PRN$number")
        }
    }

    /** Every ancestor directory of [rel], shallowest first (excluding [rel] itself). */
    fun ancestors(rel: String): List<String> {
        val parts = rel.trim('/').split('/').filter { it.isNotEmpty() }
        val res = ArrayList<String>()
        var acc = ""
        for (k in 0 until parts.size - 1) {
            acc = if (acc.isEmpty()) parts[k] else "$acc/${parts[k]}"
            res.add(acc)
        }
        return res
    }
}
