package com.opensync.foldersync.provider

import java.security.MessageDigest
import java.util.Base64

internal object SftpHostKeyPin {
    private val fingerprintPattern = Regex("SHA256:[A-Za-z0-9+/]{43}")

    fun normalize(fingerprint: String): String? = fingerprint.trim().takeIf(fingerprintPattern::matches)

    fun matches(fingerprint: String, hostKey: ByteArray): Boolean {
        val expected = normalize(fingerprint) ?: return false
        val digest = MessageDigest.getInstance("SHA-256").digest(hostKey)
        val actual = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.US_ASCII),
            actual.toByteArray(Charsets.US_ASCII)
        )
    }
}