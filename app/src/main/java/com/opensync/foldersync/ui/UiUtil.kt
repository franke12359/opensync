package com.opensync.foldersync.ui

import com.opensync.foldersync.Graph
import com.opensync.foldersync.R

import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** Formats bytes for display or transport. */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var i = 0
    while (value >= 1024 && i < units.size - 1) {
        value /= 1024; i++
    }
    return if (i == 0) "${bytes} B" else String.format(Locale.getDefault(), "%.1f %s", value, units[i])
}

/** Formats timestamp for display or transport. */
fun formatTimestamp(time: Long): String =
    if (time <= 0) Graph.appContext.getString(R.string.never)
    else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))
