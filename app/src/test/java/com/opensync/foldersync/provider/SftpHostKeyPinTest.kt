package com.opensync.foldersync.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SftpHostKeyPinTest {

    @Test
    fun matchesStandardSha256Fingerprint() {
        val pin = "SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0"

        assertTrue(SftpHostKeyPin.matches(pin, "abc".toByteArray()))
        assertFalse(SftpHostKeyPin.matches("SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "abc".toByteArray()))
        assertFalse(SftpHostKeyPin.matches("", "abc".toByteArray()))
    }

    @Test
    fun missingPinFailsClosedBeforeConnecting() {
        val provider = SftpProvider("example.invalid", 22, "user", "password", "/")

        assertThrows(IOException::class.java) { provider.connect() }
    }
}