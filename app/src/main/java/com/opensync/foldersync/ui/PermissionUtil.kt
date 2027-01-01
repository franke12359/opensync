package com.opensync.foldersync.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

enum class WireGuardAccessState {
    NOT_INSTALLED,
    CONTROL_API_UNAVAILABLE,
    PERMISSION_REQUIRED,
    PERMISSION_GRANTED
}

internal fun resolveWireGuardAccessState(
    appInstalled: Boolean,
    controlPermissionDefined: Boolean,
    permissionGranted: Boolean
): WireGuardAccessState = when {
    !appInstalled -> WireGuardAccessState.NOT_INSTALLED
    !controlPermissionDefined -> WireGuardAccessState.CONTROL_API_UNAVAILABLE
    permissionGranted -> WireGuardAccessState.PERMISSION_GRANTED
    else -> WireGuardAccessState.PERMISSION_REQUIRED
}

/** Helpers around the storage/media permissions the app needs. */
object PermissionUtil {
    const val WIREGUARD_PACKAGE = "com.wireguard.android"
    const val WIREGUARD_CONTROL_PERMISSION = "com.wireguard.android.permission.CONTROL_TUNNELS"

    /** Reports whether all files access is available in the current context. */
    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

    /** Reports whether notifications can be posted on the current Android version. */
    fun hasNotificationPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true

    /** Reports whether Android currently exempts the app from battery-optimization restrictions. */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** Checks whether the official WireGuard app exposes its documented remote-control permission. */
    fun wireGuardAccessState(context: Context): WireGuardAccessState {
        val packageManager = context.packageManager
        val appInstalled = runCatching {
            packageManager.getPackageInfo(WIREGUARD_PACKAGE, 0)
        }.isSuccess
        val permissionInfo = runCatching {
            packageManager.getPermissionInfo(WIREGUARD_CONTROL_PERMISSION, 0)
        }.getOrNull()
        val permissionDefined = permissionInfo?.packageName == WIREGUARD_PACKAGE
        val permissionGranted = appInstalled && permissionDefined &&
            ContextCompat.checkSelfPermission(context, WIREGUARD_CONTROL_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        return resolveWireGuardAccessState(appInstalled, permissionDefined, permissionGranted)
    }


    /** Reports whether the user can still grant any supported permission from the app UI. */
    fun hasMissingUserManagedPermission(context: Context): Boolean =
        !hasAllFilesAccess() || !hasNotificationPermission(context) ||
            !isIgnoringBatteryOptimizations(context) ||
            wireGuardAccessState(context) == WireGuardAccessState.PERMISSION_REQUIRED

    /** Permissions required to read device photos/videos via MediaStore. */
    val mediaPermissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    /** Reports whether media access is available in the current context. */
    fun hasMediaAccess(context: Context): Boolean =
        hasAllFilesAccess() || mediaPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    /** Provides the all files intent result required by the permission util component. */
    fun allFilesIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }
}
