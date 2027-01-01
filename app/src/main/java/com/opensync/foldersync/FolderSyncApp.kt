package com.opensync.foldersync

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import com.opensync.foldersync.update.AppPrefs
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Application entry point: sets up the DI graph, notification channel, WorkManager and Coil. */
class FolderSyncApp : Application(), Configuration.Provider, ImageLoaderFactory {

    /** Initializes the component and restores state provided by the Android lifecycle. */
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        Notifications.createChannels(this)
        PDFBoxResourceLoader.init(this)
        // Preserve queued sync schedules, replacing only requests with the obsolete Doze constraint.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val missingDocumentation = Graph.documentation.preload { asset ->
                assets.open(asset).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            if (missingDocumentation.isNotEmpty()) {
                Log.w("FolderSyncApp", "Could not load documentation assets: ${missingDocumentation.joinToString()}")
            }
            runCatching { Graph.database.syncLogDao().sanitizeOversizedDetails() }
            runCatching {
                val cutoff = AppPrefs(this@FolderSyncApp).syncLogRetention.cutoff(System.currentTimeMillis())
                if (cutoff != null) Graph.database.syncLogDao().deleteExpiredBefore(cutoff)
            }
            runCatching { Graph.syncManager.rescheduleAll(preserveExistingSchedules = true) }
                .onFailure { Log.w("FolderSyncApp", "Could not reconcile scheduled sync work.", it) }
            runCatching { com.opensync.foldersync.widget.NotesSyncWorker.reschedule(this@FolderSyncApp) }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.INFO)
            .build()

    // App-wide Coil loader that can also decode video frames for gallery thumbnails.
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components { add(VideoFrameDecoder.Factory()) }
            .crossfade(true)
            .build()
}
