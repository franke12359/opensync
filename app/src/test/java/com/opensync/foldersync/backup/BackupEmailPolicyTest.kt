package com.opensync.foldersync.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupEmailPolicyTest {
    @Test
    fun emailAttemptIsLimitedToOnePerLocalDay() {
        val today = BackupEmailPolicy.localDayKey(1_800_000_000_000L)

        assertTrue(BackupEmailPolicy.canAttempt("", today))
        assertFalse(BackupEmailPolicy.canAttempt(today, today))
        assertTrue(BackupEmailPolicy.canAttempt(today, BackupEmailPolicy.localDayKey(1_800_172_800_000L)))
    }

    @Test
    fun smtpConfigurationRequiresTlsConnectionFieldsAndPairedCredentials() {
        val valid = BackupEmailConfig(
            enabled = true,
            recipient = "recipient@example.test",
            host = "smtp.example.test",
            port = 587,
            username = "account",
            password = "secret",
            sender = "sender@example.test",
            implicitTls = false
        )

        assertNull(valid.validationError())
        assertEquals("SMTP port must be between 1 and 65535", valid.copy(port = 0).validationError())
        assertEquals(
            "SMTP username and password must both be set, or both be empty",
            valid.copy(password = "").validationError()
        )
        assertFalse(valid.copy(enabled = false).validationError() == null)
    }
}