package com.opensync.foldersync.data

import androidx.room.TypeConverter
import org.json.JSONArray

/** Stores enum columns as their name strings. */
class Converters {
    @TypeConverter fun toAccountType(v: String): AccountType = AccountType.valueOf(v)
    @TypeConverter fun fromAccountType(v: AccountType): String = v.name

    @TypeConverter fun toVpnType(v: String): VpnType = runCatching { VpnType.valueOf(v) }.getOrDefault(VpnType.IPSEC_XAUTH_PSK)
    @TypeConverter fun fromVpnType(v: VpnType): String = v.name

    @TypeConverter fun toSyncDirection(v: String): SyncDirection = SyncDirection.valueOf(v)
    @TypeConverter fun fromSyncDirection(v: SyncDirection): String = v.name

    @TypeConverter fun toSyncMode(v: String): SyncMode = SyncMode.valueOf(v)
    @TypeConverter fun fromSyncMode(v: SyncMode): String = v.name

    @TypeConverter fun toConflictRule(v: String): ConflictRule = ConflictRule.valueOf(v)
    @TypeConverter fun fromConflictRule(v: ConflictRule): String = v.name

    @TypeConverter fun toScheduleMode(v: String): ScheduleMode = ScheduleMode.valueOf(v)
    @TypeConverter fun fromScheduleMode(v: ScheduleMode): String = v.name

    @TypeConverter fun toStringList(v: String): List<String> =
        runCatching { JSONArray(v).let { array -> List(array.length()) { index -> array.getString(index) } } }
            .getOrElse { listOf(v).filter(String::isNotBlank) }

    @TypeConverter fun fromStringList(v: List<String>): String =
        JSONArray().apply { v.forEach(::put) }.toString()
}
