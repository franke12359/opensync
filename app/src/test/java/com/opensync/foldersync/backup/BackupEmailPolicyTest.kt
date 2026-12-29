package com.opensync.foldersync.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Date
import java.util.Properties
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

class BackupEmailPolicyTest {
    @Test
    fun emailAboutContentStopsBeforeThirdMarkdownHeading() {
        val readme = "# OpenSync\n\nIntroduction.\n\n## Features\n\nFeature details.\n\n### Requirements\n\nMore details.\n"

        assertEquals(
            "# OpenSync\n\nIntroduction.\n\n## Features\n\nFeature details.",
            truncateReadmeBeforeThirdHeading(readme)
        )
    }

    @Test
    fun emailAboutContentIgnoresHeadingsInsideFencedCodeBlocks() {
        val readme = "# OpenSync\n\n```markdown\n## Example\n```\n\n## Features\n\nText.\n\n## Requirements\n\nDetails."

        assertEquals(
            "# OpenSync\n\n```markdown\n## Example\n```\n\n## Features\n\nText.",
            truncateReadmeBeforeThirdHeading(readme)
        )
    }

    @Test
    fun emailAboutContentIsUnchangedWhenThereAreFewerThanThreeHeadings() {
        val readme = "# OpenSync\n\n## Features\n\nText."

        assertEquals(readme, truncateReadmeBeforeThirdHeading(readme))
    }

    @Test
    fun emailTextUsesPortableReplacementsAndRemovesNonPrintableCharacters() {
        val source = "Grüße, Straße – \u200B😀!\u0000\u0009\r\n"

        val result = BackupEmailSender.sanitizeEmailText(source)

        assertEquals("Gruesse, Strasse  !\n", result)
        assertTrue(result.all { it.code in 0x20..0x7e || it == '\n' })
        assertEquals("Subject Injected", BackupEmailSender.sanitizeEmailSubject("Subject\r\nInjected"))
    }

    @Test
    fun diagnosticLogIsClearedOnlyAfterSuccessfulSyncAndEmail() {
        assertTrue(BackupEmailPolicy.shouldClearDiagnosticLog(syncSucceeded = true, emailSent = true))
        assertFalse(BackupEmailPolicy.shouldClearDiagnosticLog(syncSucceeded = true, emailSent = false))
        assertFalse(BackupEmailPolicy.shouldClearDiagnosticLog(syncSucceeded = false, emailSent = true))
        assertFalse(BackupEmailPolicy.shouldClearDiagnosticLog(syncSucceeded = false, emailSent = false))
    }

    @Test
    fun backupEmailIdentifiesManualAndScheduledTriggersInSubjectAndReport() {
        assertEquals("Manual", BackupEmailPolicy.triggerLabel(isScheduled = false))
        assertEquals("Scheduled", BackupEmailPolicy.triggerLabel(isScheduled = true))
    }

    @Test
    fun noSyncDiagnosticEmailIsOnlySentForVerboseScheduledEventsWithoutSync() {
        assertTrue(
            BackupEmailPolicy.shouldSendNoSyncDiagnosticEmail(
                isScheduled = true,
                synchronizationStarted = false,
                conciseLogging = false
            )
        )
        assertFalse(
            BackupEmailPolicy.shouldSendNoSyncDiagnosticEmail(
                isScheduled = false,
                synchronizationStarted = false,
                conciseLogging = false
            )
        )
        assertFalse(
            BackupEmailPolicy.shouldSendNoSyncDiagnosticEmail(
                isScheduled = true,
                synchronizationStarted = true,
                conciseLogging = false
            )
        )
        assertFalse(
            BackupEmailPolicy.shouldSendNoSyncDiagnosticEmail(
                isScheduled = true,
                synchronizationStarted = false,
                conciseLogging = true
            )
        )
    }

    @Test
    fun sendLogsValidationFailureWithoutAttemptingTransport() {
        val events = mutableListOf<String>()
        val config = BackupEmailConfig(
            enabled = false,
            recipient = "recipient@example.test",
            host = "smtp.example.test",
            port = 587,
            username = "",
            password = "",
            sender = "sender@example.test",
            implicitTls = false
        )

        try {
            BackupEmailSender.send(config, "Test", "Body", onProgress = events::add)
            fail("Expected disabled email settings to be rejected")
        } catch (error: IllegalArgumentException) {
            assertTrue(events.first().contains("Validating SMTP settings"))
            assertTrue(events.last().contains("Email sending is disabled"))
        }
    }

    @Test
    fun mimeDiagnosticsCheckHeadersAndAsciiSerializationWithoutLoggingContent() {
        val now = System.currentTimeMillis()
        val session = Session.getInstance(Properties())
        val subject = "Pruefung - OpenSync"
        val body = "Gruesse! https://example.test/info"
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress("sender@example.test"))
            setRecipient(MimeMessage.RecipientType.TO, InternetAddress("recipient@example.test"))
            setSentDate(Date(now))
            setSubject(subject, "US-ASCII")
            setText(body, "US-ASCII")
            saveChanges()
        }

        val diagnostics = BackupEmailSender.diagnoseMessage(session, message, subject, body, now)

        assertTrue(diagnostics.toString(), diagnostics.any { it.contains("Date=valid and current") })
        assertTrue(diagnostics.any { it.contains("Message-ID=valid") })
        assertTrue(diagnostics.any { it.contains("US-ASCII plain-text=valid") })
        assertTrue(diagnostics.any { it.contains("ASCII-only subject/body=valid") })
        assertTrue(diagnostics.any { it.contains("US-ASCII subject round-trip=valid") })
        assertTrue(diagnostics.any { it.contains("US-ASCII body round-trip=valid") })
        assertTrue(diagnostics.any { it.contains("URLs=1") })
        assertFalse(diagnostics.any { it.contains(body) })
    }

    @Test
    fun mimeDiagnosticsListNonAsciiCharactersAndFilenameTableReplacementsWithoutContent() {
        val now = System.currentTimeMillis()
        val session = Session.getInstance(Properties())
        val subject = "Probe – OpenSync"
        val body = "Grüße, Straße\u200B"
        val message = MimeMessage(session).apply {
            setSubject(subject, "UTF-8")
            setText(body, "UTF-8")
            saveChanges()
        }

        val diagnostics = BackupEmailSender.diagnoseMessage(session, message, subject, body, now)
        val characterLog = diagnostics.joinToString("\n")

        assertTrue(characterLog, characterLog.contains("U+2013 EN DASH x1 -> U+2013 (unchanged)"))
        assertTrue(characterLog, characterLog.contains("U+00FC LATIN SMALL LETTER U WITH DIAERESIS x1 -> ue"))
        assertTrue(characterLog, characterLog.contains("U+00DF LATIN SMALL LETTER SHARP S x2 -> ss"))
        assertTrue(characterLog, characterLog.contains("U+200B ZERO WIDTH SPACE x1 -> U+200B (unchanged)"))
        assertFalse(diagnostics.any { it.contains(body) || it.contains(subject) })
    }

    @Test
    fun mimeDiagnosticsFlagMissingHeadersAndSuspiciousContentSignals() {
        val session = Session.getInstance(Properties())
        val body = "FREE money, click here!!!"
        val message = MimeMessage(session).apply {
            setText(body, "UTF-8")
            saveChanges()
            removeHeader("Date")
            removeHeader("Message-ID")
            removeHeader("Content-Type")
        }

        val diagnostics = BackupEmailSender.diagnoseMessage(session, message, "Urgent", body, 1_800_000_000_000L)

        assertTrue(diagnostics.any { it.contains("Date=missing or invalid") })
        assertTrue(diagnostics.any { it.contains("Message-ID=missing or invalid") })
        assertTrue(diagnostics.any { it.contains("Content-Type=missing") })
        assertTrue(diagnostics.any { it.contains("promotional=true") && it.contains("click prompt=true") })
        assertTrue(diagnostics.any { it.contains("repeated exclamation marks=true") })
    }

    @Test
    fun emailAttemptIsLimitedToOnePerLocalDay() {
        val today = BackupEmailPolicy.localDayKey(1_800_000_000_000L)

        assertTrue(BackupEmailPolicy.canAttempt("", today))
        assertFalse(BackupEmailPolicy.canAttempt(today, today))
        assertTrue(BackupEmailPolicy.canAttempt(today, BackupEmailPolicy.localDayKey(1_800_172_800_000L)))
    }

    @Test
    fun manualSyncEmailIgnoresDailyLimitButScheduledEmailUsesIt() {
        val today = BackupEmailPolicy.localDayKey(1_800_000_000_000L)

        assertTrue(BackupEmailPolicy.canAttempt(isScheduled = false, lastAttemptDay = today, today = today))
        assertFalse(BackupEmailPolicy.canAttempt(isScheduled = true, lastAttemptDay = today, today = today))
        assertTrue(BackupEmailPolicy.canAttempt(isScheduled = true, lastAttemptDay = "", today = today))
    }

    @Test
    fun scheduledFailedSyncEmailIgnoresDailyLimitWhileSuccessIsLimited() {
        val today = BackupEmailPolicy.localDayKey(1_800_000_000_000L)

        assertTrue(
            BackupEmailPolicy.canAttempt(
                lastSuccessfulAttemptDay = "",
                syncSucceeded = true,
                today = today
            )
        )
        assertFalse(
            BackupEmailPolicy.canAttempt(
                lastSuccessfulAttemptDay = today,
                syncSucceeded = true,
                today = today
            )
        )
        assertTrue(
            BackupEmailPolicy.canAttempt(
                isScheduled = true,
                syncSucceeded = false,
                lastSuccessfulAttemptDay = today,
                today = today
            )
        )
    }

    @Test
    fun disabledDailyLimitAllowsMultipleScheduledSuccessfulReportsPerDay() {
        val today = BackupEmailPolicy.localDayKey(1_800_000_000_000L)

        assertTrue(
            BackupEmailPolicy.canAttempt(
                isScheduled = true,
                syncSucceeded = true,
                lastSuccessfulAttemptDay = today,
                today = today,
                dailyLimitEnabled = false
            )
        )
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