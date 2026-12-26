package com.opensync.foldersync.backup

import java.util.Date
import java.util.Locale
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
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
}

/** Sends a plain-text backup report through a certificate-verified TLS SMTP connection. */
object BackupEmailSender {
    /** Validates required fields and parses both email addresses before attempting delivery. */
    fun validate(config: BackupEmailConfig) {
        config.validationError()?.let { throw IllegalArgumentException(it) }
        InternetAddress(config.recipient.trim()).validate()
        InternetAddress(config.sender.trim()).validate()
    }

    /** Sends [body] as a UTF-8 plain-text email using verified implicit TLS or required STARTTLS. */
    fun send(config: BackupEmailConfig, subject: String, body: String) {
        validate(config)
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
        val message = MimeMessage(session).apply {
            setFrom(sender)
            setRecipient(Message.RecipientType.TO, recipient)
            setSentDate(Date())
            setSubject(subject, "UTF-8")
            setText(body, "UTF-8")
        }
        Transport.send(message)
    }
}