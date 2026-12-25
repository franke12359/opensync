package com.opensync.foldersync.util

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer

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

    /** Convert common German and Danish filename characters to portable ASCII equivalents. */
    fun portableFileName(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC)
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
        .replace(' ', '_')

    /** Shortens a filename to the common 255-byte component limit without splitting Unicode characters. */
    fun shortenFileName(name: String): String {
        if (name.toByteArray(StandardCharsets.UTF_8).size <= MAX_FILE_NAME_BYTES) return name

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val marker = "~${digest.take(16)}"
        val extensionStart = name.lastIndexOf('.').takeIf { it > 0 && it < name.lastIndex }
        val extension = extensionStart?.let { name.substring(it) }.orEmpty()
        val markerBytes = marker.toByteArray(StandardCharsets.UTF_8).size
        val extensionBudget = (MAX_FILE_NAME_BYTES - markerBytes - 1).coerceAtLeast(0)
        val safeExtension = takeUtf8Prefix(extension, extensionBudget)
        val prefixBudget = (MAX_FILE_NAME_BYTES - markerBytes - safeExtension.toByteArray(StandardCharsets.UTF_8).size)
            .coerceAtLeast(0)
        val base = extensionStart?.let { name.substring(0, it) } ?: name
        return takeUtf8Prefix(base, prefixBudget) + marker + safeExtension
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

    private const val MAX_FILE_NAME_BYTES = 255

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
