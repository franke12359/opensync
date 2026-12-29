package com.opensync.foldersync.backup

import com.opensync.foldersync.util.PathUtil
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.ParsePosition
import java.util.Date
import java.util.Locale
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.ContentType
import javax.mail.internet.InternetAddress
import javax.mail.internet.MailDateFormat
import javax.mail.internet.MimeMessage

/** SMTP connection and addressing settings used to deliver a completed backup report. */
data class BackupEmailConfig(
    val enabled: Boolean,
    val recipient: String,
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val sender: String,
    val implicitTls: Boolean
) {
    /** Returns the first configuration problem, or `null` when the settings are internally valid. */
    fun validationError(): String? = when {
        !enabled -> "Email sending is disabled"
        recipient.isBlank() -> "Recipient address is missing"
        host.isBlank() -> "SMTP server is missing"
        port !in 1..65535 -> "SMTP port must be between 1 and 65535"
        sender.isBlank() -> "Sender address is missing"
        username.isBlank() != password.isBlank() -> "SMTP username and password must both be set, or both be empty"
        else -> null
    }
}

object BackupEmailPolicy {
    /** Formats a timestamp as a local-calendar-day key for the once-per-day send limit. */
    fun localDayKey(nowMillis: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(nowMillis))

    /** Allows an attempt only when no attempt has already been reserved for [today]. */
    fun canAttempt(lastAttemptDay: String, today: String): Boolean = lastAttemptDay != today

    /** Failed sync reports are never limited; successful reports are limited to one per day. */
    fun canAttempt(
        lastSuccessfulAttemptDay: String,
        syncSucceeded: Boolean,
        today: String
    ): Boolean = !syncSucceeded || canAttempt(lastSuccessfulAttemptDay, today)

    /** Applies the optional daily limit to scheduled successful reports only. */
    fun canAttempt(
        isScheduled: Boolean,
        syncSucceeded: Boolean,
        lastSuccessfulAttemptDay: String,
        today: String,
        dailyLimitEnabled: Boolean = true
    ): Boolean = !dailyLimitEnabled || !isScheduled || canAttempt(lastSuccessfulAttemptDay, syncSucceeded, today)

    /** Manual syncs are not subject to the daily limit. */
    fun canAttempt(isScheduled: Boolean, lastAttemptDay: String, today: String): Boolean =
        !isScheduled || canAttempt(lastAttemptDay, today)

    /** Formats the run trigger consistently for the report body and subject. */
    fun triggerLabel(isScheduled: Boolean): String = if (isScheduled) "Scheduled" else "Manual"

    /** No-sync diagnostic reports are sent only for verbose scheduled events. */
    fun shouldSendNoSyncDiagnosticEmail(
        isScheduled: Boolean,
        synchronizationStarted: Boolean,
        conciseLogging: Boolean
    ): Boolean = isScheduled && !synchronizationStarted && !conciseLogging

    /** Clears the shared diagnostic history only after both operations completed successfully. */
    fun shouldClearDiagnosticLog(syncSucceeded: Boolean, emailSent: Boolean): Boolean =
        syncSucceeded && emailSent
}

/** Sends an ASCII plain-text backup report through a certificate-verified TLS SMTP connection. */
object BackupEmailSender {
    private data class MimeRoundTrip(
        val serializedSize: Int,
        val isPlainText: Boolean,
        val isAscii: Boolean,
        val bodyMatches: Boolean,
        val subjectMatches: Boolean
    )

    /** Validates required fields and parses both email addresses before attempting delivery. */
    fun validate(config: BackupEmailConfig) {
        config.validationError()?.let { throw IllegalArgumentException(it) }
        InternetAddress(config.recipient.trim()).validate()
        InternetAddress(config.sender.trim()).validate()
    }

    /** Sends [body] as an ASCII plain-text email using verified implicit TLS or required STARTTLS. */
    fun send(
        config: BackupEmailConfig,
        subject: String,
        body: String,
        onProgress: (String) -> Unit = {}
    ) {
        fun report(message: String) {
            runCatching { onProgress(message) }
        }

        report("Validating SMTP settings.")
        try {
            validate(config)
            report("SMTP settings validated.")

            val recipient = InternetAddress(config.recipient.trim())
            val sender = InternetAddress(config.sender.trim())
            val username = config.username.trim()
            val properties = Properties().apply {
                put("mail.smtp.host", config.host.trim())
                put("mail.smtp.port", config.port.toString())
                put("mail.smtp.auth", username.isNotEmpty().toString())
                put("mail.smtp.connectiontimeout", "20000")
                put("mail.smtp.timeout", "20000")
                put("mail.smtp.writetimeout", "20000")
                put("mail.smtp.ssl.checkserveridentity", "true")
                if (config.implicitTls) {
                    put("mail.smtp.ssl.enable", "true")
                } else {
                    put("mail.smtp.starttls.enable", "true")
                    put("mail.smtp.starttls.required", "true")
                }
            }
            val authenticator = if (username.isNotEmpty()) {
                object : Authenticator() {
                    /** Supplies the configured SMTP credentials when the mail session requests them. */
                    override fun getPasswordAuthentication() =
                        PasswordAuthentication(username, config.password)
                }
            } else {
                null
            }
            val session = Session.getInstance(properties, authenticator)
            val emailSubject = sanitizeEmailSubject(subject)
            val emailBody = sanitizeEmailText(body)
            if (emailSubject != subject || emailBody != body) {
                report("Email text sanitized to printable ASCII; body line breaks preserved.")
            }
            val message = MimeMessage(session).apply {
                setFrom(sender)
                setRecipient(Message.RecipientType.TO, recipient)
                setSentDate(Date())
                setSubject(emailSubject, EMAIL_CHARSET)
                setText(emailBody, EMAIL_CHARSET)
                saveChanges()
            }
            report("Email message prepared (${emailBody.length} characters).")
            runCatching { diagnoseMessage(session, message, emailSubject, emailBody).forEach(::report) }
                .onFailure { report("MIME diagnostics failed: ${describeError(it)}") }

            var transport: Transport? = null
            try {
                report("Opening SMTP transport.")
                transport = session.getTransport("smtp")
                report("Connecting to SMTP server using ${if (config.implicitTls) "implicit TLS" else "required STARTTLS"}.")
                transport.connect(
                    config.host.trim(),
                    config.port,
                    username.takeIf { it.isNotEmpty() },
                    config.password.takeIf { username.isNotEmpty() }
                )
                report("SMTP connection established; submitting the email.")
                val recipients = message.allRecipients
                    ?: throw IllegalStateException("No email recipient was resolved")
                transport.sendMessage(message, recipients)
                report("SMTP server accepted the email.")
            } finally {
                runCatching { transport?.close() }
                    .onFailure { report("Closing SMTP connection failed: ${describeError(it)}") }
            }
        } catch (error: Exception) {
            report("Email sending failed: ${describeError(error)}")
            throw error
        }
    }

    internal fun sanitizeEmailSubject(subject: String): String = sanitizeEmailText(subject).replace('\n', ' ')

    internal fun sanitizeEmailText(text: String): String = buildString {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            if (codePoint in 0x20..0x7e || codePoint == '\n'.code) {
                appendCodePoint(codePoint)
            } else if (codePoint > 0x7f) {
                PathUtil.portableFileNameCharacterReplacement(codePoint).forEach { replacement ->
                    if (replacement.code in 0x20..0x7e) append(replacement)
                }
            }
        }
    }

    /** Logs MIME metadata and aggregate content signals without recording addresses, IDs, or text. */
    internal fun diagnoseMessage(
        session: Session,
        message: MimeMessage,
        subject: String,
        body: String,
        nowMillis: Long = System.currentTimeMillis()
    ): List<String> {
        val dateHeader = message.getHeader("Date", null)
        val datePosition = ParsePosition(0)
        val parsedDate = dateHeader?.let { runCatching { MailDateFormat().parse(it, datePosition) }.getOrNull() }
        val unparsedDateSuffix = dateHeader?.substring(datePosition.index.coerceAtMost(dateHeader.length)).orEmpty()
        val dateValid = parsedDate != null &&
            (datePosition.index == dateHeader.length || DATE_COMMENT_SUFFIX_PATTERN.matches(unparsedDateSuffix))
        val dateStatus = when {
            !dateValid -> "missing or invalid"
            kotlin.math.abs(parsedDate!!.time - nowMillis) > MAX_TIMESTAMP_SKEW_MILLIS -> "valid but differs from device clock by more than five minutes"
            else -> "valid and current"
        }

        val messageId = message.getHeader("Message-ID", null)
        val messageIdValid = messageId != null && MESSAGE_ID_PATTERN.matches(messageId)
        val mimeVersion = message.getHeader("MIME-Version", null)
        val mimeVersionValid = mimeVersion?.trim() == "1.0"

        val contentTypeHeader = message.getHeader("Content-Type", null)
        val contentType = contentTypeHeader?.let { runCatching { ContentType(it) }.getOrNull() }
        val contentTypeValid = contentType?.let {
            it.primaryType.equals("text", ignoreCase = true) &&
                it.subType.equals("plain", ignoreCase = true) &&
                it.getParameter("charset").equals(EMAIL_CHARSET, ignoreCase = true)
        } == true
        val encoding = message.getEncoding()?.lowercase(Locale.ROOT)
        val encodingStatus = when (encoding) {
            null -> "default 7bit"
            "7bit", "8bit", "quoted-printable", "base64" -> encoding
            else -> "unrecognized"
        }

        val roundTrip = runCatching {
            val serialized = ByteArrayOutputStream().use { output ->
                message.writeTo(output)
                output.toByteArray()
            }
            val parsed = MimeMessage(session, ByteArrayInputStream(serialized))
            val decodedBody = parsed.content as? String
            val bodyMatches = decodedBody != null && normalizeLineEndings(decodedBody) == normalizeLineEndings(body)
            MimeRoundTrip(
                serializedSize = serialized.size,
                isPlainText = parsed.isMimeType("text/plain"),
                isAscii = subject.all(::isPrintableAscii) && decodedBody?.all(::isAsciiBodyCharacter) == true,
                bodyMatches = bodyMatches,
                subjectMatches = parsed.subject == subject
            )
        }
        val mimeStatus = roundTrip.fold(
            onSuccess = { check ->
                "serialized bytes=${check.serializedSize}; parsed text/plain=${check.isPlainText}; " +
                    "ASCII-only subject/body=${if (check.isAscii) "valid" else "invalid"}; " +
                    "US-ASCII subject round-trip=${if (check.subjectMatches) "valid" else "mismatch"}; " +
                    "US-ASCII body round-trip=${if (check.bodyMatches) "valid" else "mismatch"}"
            },
            onFailure = { "serialization or parse failed: ${describeError(it)}" }
        )

        return listOf(
            "Message headers: Date=$dateStatus (header=${dateHeader?.let(::safeHeaderValue) ?: "missing"}); " +
                "Message-ID=${if (messageIdValid) "valid" else "missing or invalid"}; " +
                "MIME-Version=${if (mimeVersionValid) "valid" else "missing or invalid"}.",
            "MIME content: Content-Type=${contentTypeHeader?.let(::safeHeaderValue) ?: "missing"}; " +
                "US-ASCII plain-text=${if (contentTypeValid) "valid" else "missing or invalid"}; " +
                "transfer-encoding=$encodingStatus; $mimeStatus.",
            contentSignals(subject, body)
        ) + nonAsciiCharacterSignals(subject, body)
    }

    private fun contentSignals(subject: String, body: String): String {
        val content = "$subject\n$body"
        val lowered = content.lowercase(Locale.ROOT)
        val uppercaseLetters = content.count { it.isLetter() && it.isUpperCase() }
        val letters = content.count { it.isLetter() }
        val uppercaseRatio = if (letters == 0) 0.0 else uppercaseLetters.toDouble() / letters
        return "Possible spam-like content signals (not a spam verdict): URLs=${URL_PATTERN.findAll(content).count()}; " +
            "HTML tags=${HTML_TAG_PATTERN.findAll(content).count()}; " +
            "promotional=${containsAnyPhrase(lowered, PROMOTIONAL_PHRASES)}; " +
            "urgent=${containsAnyPhrase(lowered, URGENT_PHRASES)}; " +
            "winner/claim=${containsAnyPhrase(lowered, WINNER_PHRASES)}; " +
            "click prompt=${containsAnyPhrase(lowered, CLICK_PHRASES)}; " +
            "uppercase-heavy=${letters >= 50 && uppercaseRatio >= 0.4}; " +
            "repeated exclamation marks=${EXCLAMATION_PATTERN.containsMatchIn(content)}."
    }

    private fun nonAsciiCharacterSignals(subject: String, body: String): List<String> =
        listOf("subject" to subject, "body" to body).flatMap { (part, text) ->
            val counts = mutableMapOf<Int, Int>()
            var index = 0
            while (index < text.length) {
                val codePoint = text.codePointAt(index)
                index += Character.charCount(codePoint)
                if (codePoint > 0x7f) counts[codePoint] = (counts[codePoint] ?: 0) + 1
            }
            if (counts.isEmpty()) {
                listOf("Email $part non-ASCII characters: none.")
            } else {
                val entries = counts.toSortedMap().map { (codePoint, count) ->
                    val code = formatCodePoint(codePoint)
                    val name = Character.getName(codePoint)?.let(::escapeNonAscii) ?: "UNNAMED"
                    val original = String(Character.toChars(codePoint))
                    val replacement = PathUtil.portableFileNameCharacterReplacement(codePoint)
                    val replacementText = when {
                        replacement.isEmpty() -> "<removed>"
                        replacement == original -> "${escapeNonAscii(replacement)} (unchanged)"
                        else -> escapeNonAscii(replacement)
                    }
                    "$code $name x$count -> $replacementText"
                }
                entries.chunked(MAX_UNICODE_LOG_ENTRIES_PER_LINE).mapIndexed { batch, batchEntries ->
                    "Email $part non-ASCII characters [${batch + 1}/${(entries.size + MAX_UNICODE_LOG_ENTRIES_PER_LINE - 1) / MAX_UNICODE_LOG_ENTRIES_PER_LINE}] " +
                        "(content omitted; portable-filename replacements): ${batchEntries.joinToString("; ")}."
                }
            }
        }

    private fun escapeNonAscii(value: String): String = buildString {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            index += Character.charCount(codePoint)
            if (codePoint in 0x20..0x7e) appendCodePoint(codePoint) else append(formatCodePoint(codePoint))
        }
    }

    private fun formatCodePoint(codePoint: Int): String = "U+%04X".format(Locale.ROOT, codePoint)

    private fun isPrintableAscii(character: Char): Boolean = character.code in 0x20..0x7e

    private fun isAsciiBodyCharacter(character: Char): Boolean = isPrintableAscii(character) || character == '\n'

    private fun containsAnyPhrase(content: String, phrases: List<String>): Boolean = phrases.any { phrase ->
        Regex("(?<![\\p{L}\\p{N}])${Regex.escape(phrase)}(?![\\p{L}\\p{N}])").containsMatchIn(content)
    }

    private fun normalizeLineEndings(value: String): String = value.replace("\r\n", "\n").replace('\r', '\n')

    private fun safeHeaderValue(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ').take(200)

    private fun describeError(error: Throwable): String {
        val nested = (error as? MessagingException)?.nextException
        return listOfNotNull(error.javaClass.simpleName, error.message, nested?.message)
            .joinToString(": ")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .take(1_000)
    }

    private val MESSAGE_ID_PATTERN = Regex("^<[^<>\\s@]+@[^<>\\s@]+>$")
    private val DATE_COMMENT_SUFFIX_PATTERN = Regex("(?:\\s*\\([^()]*\\))*\\s*")
    private val URL_PATTERN = Regex("(?i)\\b(?:https?://|www\\.)[^\\s<>]+")
    private val HTML_TAG_PATTERN = Regex("(?i)<\\s*/?\\s*[a-z][^>]*>")
    private val EXCLAMATION_PATTERN = Regex("!{3,}")
    private val PROMOTIONAL_PHRASES = listOf("free", "gratis", "kostenlos", "free money")
    private val URGENT_PHRASES = listOf("urgent", "immediately", "dringend", "sofort")
    private val WINNER_PHRASES = listOf("winner", "gewinner", "you have won", "sie haben gewonnen")
    private val CLICK_PHRASES = listOf("click here", "click now", "klicken sie hier", "jetzt klicken")
    private const val MAX_TIMESTAMP_SKEW_MILLIS = 5 * 60 * 1000L
    private const val MAX_UNICODE_LOG_ENTRIES_PER_LINE = 20
    private const val EMAIL_CHARSET = "US-ASCII"
}