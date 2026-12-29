package com.opensync.foldersync.backup

import com.opensync.foldersync.data.Account
import com.opensync.foldersync.data.AccountType
import com.opensync.foldersync.data.ConflictRule
import com.opensync.foldersync.data.FolderPair
import com.opensync.foldersync.data.ScheduleMode
import com.opensync.foldersync.data.SyncDirection
import com.opensync.foldersync.data.SyncMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsBackupCodecTest {

    @Test
    fun sealedPayloadOpensWithTheSamePassphrase() {
        val payload = """{"accounts":[],"note":"héllo ✓"}"""
        val file = SettingsBackupCodec.seal(payload, "correct horse".toCharArray())
        assertEquals(payload, SettingsBackupCodec.open(file, "correct horse".toCharArray()))
    }

    @Test
    fun theFileDoesNotContainThePayloadInTheClear() {
        val file = String(SettingsBackupCodec.seal("""{"password":"hunter2"}""", "pw".toCharArray()))
        assertFalse(file.contains("hunter2"))
    }

    @Test
    fun wrongPassphraseIsReportedAsSuch() {
        val file = SettingsBackupCodec.seal("{}", "right".toCharArray())
        assertThrows(SettingsBackupCodec.BadPassphraseException::class.java) {
            SettingsBackupCodec.open(file, "wrong".toCharArray())
        }
    }

    @Test
    fun aFileThatIsNotABackupIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            SettingsBackupCodec.open("just some text".toByteArray(), "pw".toCharArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SettingsBackupCodec.open("""{"format":"something-else"}""".toByteArray(), "pw".toCharArray())
        }
    }

    @Test
    fun accountSurvivesARoundTripWithItsPlaintextPassword() {
        val account = Account(
            id = 7, name = "NAS", type = AccountType.SMB, host = "vfs4", port = 445,
            username = "rich", passwordEnc = "keystore-ciphertext", basePath = "/storage",
            useTls = true, passiveMode = false, allowSelfSigned = true, domain = "WORKGROUP",
            sshHostKeyFingerprint = "SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0"
        )
        val json = JSONObject(SettingsBackupCodec.accountToJson(account, "s3cret").toString())
        val (back, password) = SettingsBackupCodec.accountFromJson(json)!!
        // The id is the new phone's to assign, and the old phone's ciphertext is meaningless there.
        assertEquals(account.copy(id = 0, passwordEnc = ""), back)
        assertEquals("s3cret", password)
        assertEquals(7L, json.getLong("id"))
        assertFalse(json.toString().contains("keystore-ciphertext"))
    }

    @Test
    fun anUnknownAccountTypeIsSkippedRatherThanCrashing() {
        assertNull(SettingsBackupCodec.accountFromJson(JSONObject().put("name", "x").put("type", "FLOPPY")))
    }

    @Test
    fun pairSurvivesARoundTripButNotItsSyncHistory() {
        val pair = FolderPair(
            id = 3, name = "Photos", localFolder = "/storage/emulated/0/DCIM", remoteAccountId = 7,
            additionalLocalFolders = listOf("/storage/emulated/0/Download"),
            remoteFolder = "sync/photos", syncMode = SyncMode.BACKUP, direction = SyncDirection.TO_REMOTE,
            conflictRule = ConflictRule.LOCAL_WINS, deleteOrphans = true, includeSubfolders = false,
            versionExistingFiles = false,
            includeFilter = "*.jpg", excludeFilter = ".trash", scheduleMode = ScheduleMode.DAILY,
            scheduleMinutes = 30, dailyHour = 4, dailyMinute = 15, daysOfWeek = 0b0111110,
            requireWifi = false, requireCharging = true, enabled = false,
            lastSyncTime = 123456789, lastStatus = "OK"
        )
        val json = SettingsBackupCodec.pairToJson(pair)
        assertEquals(false, json.getBoolean("requireWifi"))
        assertFalse(json.has("wifiSsid"))
        assertEquals(listOf("/storage/emulated/0/DCIM", "/storage/emulated/0/Download"),
            List(json.getJSONArray("localFolders").length()) { json.getJSONArray("localFolders").getString(it) })
        val back = SettingsBackupCodec.pairFromJson(JSONObject(json.toString()))
        assertEquals(pair.copy(id = 0, lastSyncTime = 0, lastStatus = ""), back)
    }

    @Test
    fun settingsBackupWithoutModeKeepsThePreviousDirectionBehavior() {
        val pair = FolderPair(
            name = "Old download pair", localFolder = "/local", direction = SyncDirection.FROM_REMOTE,
            syncMode = SyncMode.LEGACY
        )
        val oldJson = SettingsBackupCodec.pairToJson(pair).apply {
            remove("syncMode")
            remove("versionExistingFiles")
            remove("requireWifi")
            remove("localFolders")
            put("wifiSsid", "Old Wi-Fi")
        }

        val restored = SettingsBackupCodec.pairFromJson(oldJson)

        assertEquals(SyncMode.LEGACY, restored.syncMode)
        assertEquals(SyncDirection.FROM_REMOTE, restored.direction)
        assertEquals(true, restored.versionExistingFiles)
        assertEquals(true, restored.requireWifi)
        assertEquals(listOf("/local"), restored.configuredLocalFolders)
        assertFalse(SettingsBackupCodec.pairToJson(restored).has("wifiSsid"))
        assertEquals(true, SettingsBackupCodec.pairToJson(restored).getBoolean("requireWifi"))
    }

    @Test
    fun aLocalToLocalPairKeepsItsNullAccount() {
        val pair = FolderPair(name = "Mirror", localFolder = "/a", remoteAccountId = null, remoteFolder = "/b")
        val back = SettingsBackupCodec.pairFromJson(JSONObject(SettingsBackupCodec.pairToJson(pair).toString()))
        assertNull(back.remoteAccountId)
    }
}
