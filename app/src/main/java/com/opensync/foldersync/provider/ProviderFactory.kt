package com.opensync.foldersync.provider

import com.opensync.foldersync.crypto.CryptoManager
import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.AccountType
import com.opensync.foldersync.util.PathUtil

/**
 * Builds a rooted provider for the selected account.
 */
object ProviderFactory {

    /** Provides the for local result required by the provider factory component. */
    fun forLocal(absolutePath: String): StorageProvider = LocalProvider(absolutePath)

    /**
     * @param account the remote target
     * @param subPath the folder (relative to the account's base path / URL) to sync against
     */
    fun forAccount(
        account: Account,
        subPath: String,
        onActivityLog: ((String) -> Unit)? = null
    ): StorageProvider {
        val password = CryptoManager.decrypt(account.passwordEnc)
        val port = if (account.port > 0) account.port else account.defaultPort()
        val provider = when (account.type) {
            AccountType.LOCAL ->
                LocalProvider(PathUtil.join(account.basePath, subPath))

            AccountType.FTP ->
                FtpProvider(
                    host = account.host, port = port, username = account.username,
                    password = password, rootPath = PathUtil.join(account.basePath, subPath),
                    useTls = false, passiveMode = account.passiveMode,
                    allowSelfSigned = account.allowSelfSigned,
                    onActivityLog = onActivityLog ?: {}
                )

            AccountType.FTPS ->
                FtpProvider(
                    host = account.host, port = port, username = account.username,
                    password = password, rootPath = PathUtil.join(account.basePath, subPath),
                    useTls = true, passiveMode = account.passiveMode,
                    allowSelfSigned = account.allowSelfSigned,
                    onActivityLog = onActivityLog ?: {}
                )

            AccountType.SFTP ->
                SftpProvider(
                    host = account.host, port = port, username = account.username,
                    password = password, rootPath = PathUtil.join(account.basePath, subPath),
                    hostKeyFingerprint = account.sshHostKeyFingerprint
                )

            AccountType.SMB ->
                SmbProvider(
                    host = account.host, port = port, domain = account.domain,
                    username = account.username, password = password,
                    rootPath = PathUtil.join(account.basePath, subPath),
                    onActivityLog = onActivityLog ?: {}
                )

            AccountType.WEBDAV -> {
                val hostUrl = ensureScheme(account.host, account.useTls)
                val baseUrl = PathUtil.joinUrl(PathUtil.joinUrl(hostUrl, account.basePath), subPath)
                WebDavProvider(baseUrl, account.username, password, account.allowSelfSigned)
            }

            AccountType.S3 ->
                S3Provider(
                    endpoint = account.host,
                    region = account.domain.ifBlank { "us-east-1" },
                    accessKey = account.username,
                    secretKey = password,
                    bucket = account.basePath.trim('/'),
                    prefix = subPath,
                    useTls = account.useTls,
                    allowSelfSigned = account.allowSelfSigned
                )

            AccountType.DROPBOX ->
                DropboxProvider(
                    appKey = account.username,
                    refreshToken = password,
                    basePath = PathUtil.join(account.basePath, subPath)
                )

            AccountType.ONEDRIVE ->
                OneDriveProvider(
                    clientId = account.username,
                    refreshToken = password,
                    basePath = PathUtil.join(account.basePath, subPath)
                )

            AccountType.GOOGLE_DRIVE ->
                GoogleDriveProvider(
                    clientId = account.username,
                    clientSecret = account.host,
                    refreshToken = password,
                    basePath = PathUtil.join(account.basePath, subPath),
                    onRefreshTokenRotated = { fresh ->
                        OAuthTokenStore.saveRefreshToken(account.id, fresh)
                    }
                )
        }
        if (account.type == AccountType.LOCAL) return provider
        val coordinated = CoordinatedStorageProvider(
            delegate = provider,
            namespace = account.id.toString(),
            rootPath = PathUtil.join(account.basePath, subPath)
        )
        return coordinated
    }

    /** Provides the ensure scheme result required by the provider factory component. */
    private fun ensureScheme(host: String, useTls: Boolean): String {
        val h = host.trim()
        return when {
            h.startsWith("http://", true) || h.startsWith("https://", true) -> h
            useTls -> "https://$h"
            else -> "http://$h"
        }
    }
}
