package com.opensync.foldersync.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

enum class AccountType(val label: String) {
    LOCAL("Local device"),
    FTP("FTP"),
    FTPS("FTP over TLS (FTPS)"),
    SFTP("SFTP (SSH)"),
    WEBDAV("WebDAV"),
    SMB("SMB / Windows share"),
    S3("S3 cloud (AWS / B2 / Wasabi / R2 …)"),
    DROPBOX("Dropbox"),
    ONEDRIVE("OneDrive"),
    GOOGLE_DRIVE("Google Drive")
}

/** Legacy IPSec authentication modes retained for existing account data and backups. */
enum class VpnType(val label: String) {
    IPSEC_XAUTH_PSK("IPSec Xauth PSK"),
    IPSEC_IKEV2_PSK("IPSec IKEv2 PSK")
}

/**
 * A remote (or local) storage target that folder pairs sync against.
 * For [AccountType.LOCAL] only [basePath] is used. Passwords are stored encrypted
 * (see [com.opensync.foldersync.crypto.CryptoManager]).
 */
@Entity(tableName = "accounts")
data class Account(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val type: AccountType,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val passwordEnc: String = "",
    val basePath: String = "/",
    val useTls: Boolean = false,
    val passiveMode: Boolean = true,
    val allowSelfSigned: Boolean = false,
    val domain: String = "",
    @ColumnInfo(defaultValue = "''") val sshHostKeyFingerprint: String = "",
    /** Reserved account toggle; no VPN tunnel is started currently. */
    @ColumnInfo(defaultValue = "0") val useVpn: Boolean = false,
    /** Exact tunnel name configured in the official WireGuard Android app. */
    @ColumnInfo(defaultValue = "''") val wireGuardTunnelName: String = "",
    /** Legacy VPN connection details retained for database and backup compatibility. */
    @ColumnInfo(defaultValue = "'IPSEC_XAUTH_PSK'") val vpnType: VpnType = VpnType.IPSEC_XAUTH_PSK,
    @ColumnInfo(defaultValue = "''") val vpnServer: String = "",
    @ColumnInfo(defaultValue = "''") val vpnIpsecIdentifier: String = "",
    @ColumnInfo(defaultValue = "''") val vpnPskEnc: String = "",
    @ColumnInfo(defaultValue = "''") val vpnUsername: String = "",
    @ColumnInfo(defaultValue = "''") val vpnPasswordEnc: String = "",
) {
    /** Returns the default HTTP or HTTPS port selected by this endpoint's scheme. */
    fun defaultPort(): Int = when (type) {
        AccountType.FTP, AccountType.FTPS -> 21
        AccountType.SFTP -> 22
        AccountType.WEBDAV -> if (useTls) 443 else 80
        AccountType.SMB -> 445
        AccountType.S3 -> if (useTls) 443 else 80
        AccountType.DROPBOX -> 443
        AccountType.ONEDRIVE -> 443
        AccountType.GOOGLE_DRIVE -> 443
        AccountType.LOCAL -> 0
    }
}

@Dao
interface AccountDao {
    /** Observes all and exposes changes to the caller. */
    @Query("SELECT * FROM accounts ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<Account>>

    /** Returns the requested all from the current data source. */
    @Query("SELECT * FROM accounts ORDER BY name COLLATE NOCASE")
    suspend fun getAll(): List<Account>

    /** Returns the requested by id from the current data source. */
    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun getById(id: Long): Account?

    /** Adds the value to the data store. */
    @Insert
    suspend fun insert(account: Account): Long

    /** Updates the value and publishes the resulting state. */
    @Update
    suspend fun update(account: Account)

    /** Deletes the item from the selected storage. */
    @Delete
    suspend fun delete(account: Account)
}
