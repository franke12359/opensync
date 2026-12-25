package com.opensync.foldersync.widget

import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import com.opensync.foldersync.R

class NotesWidgetService : RemoteViewsService() {
    /** Handles get view factory and applies the associated action for. */
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        NotesRemoteViewsFactory(applicationContext)
}

/** Loads note titles + content snippets from the configured notes folder for the widget list. */
private class NotesRemoteViewsFactory(
    private val context: Context
) : RemoteViewsService.RemoteViewsFactory {

    private var items: List<NoteBrief> = emptyList()

    /** Initializes the component and restores state provided by the Android lifecycle. */
    override fun onCreate() {}

    /** Handles the data set changed callback and updates the associated component state. */
    override fun onDataSetChanged() {
        items = WidgetNotes.recent(context, limit = 60)
    }

    /** Returns the requested count from the current data source. */
    override fun getCount(): Int = items.size

    /** Returns the requested view at from the current data source. */
    override fun getViewAt(position: Int): RemoteViews {
        val note = items.getOrNull(position)
        val rv = RemoteViews(context.packageName, R.layout.widget_note_item)
        if (note != null) {
            rv.setTextViewText(R.id.item_title, note.title)
            // Say which account notes folder a note is from; notes on the phone need no label.
            val snippet = listOf(note.source.takeIf { it.isNotBlank() }?.let { "☁ $it" }, note.snippet)
                .filter { !it.isNullOrBlank() }.joinToString("  ·  ")
            rv.setTextViewText(R.id.item_snippet, snippet)
            rv.setOnClickFillInIntent(R.id.item_root, Intent().putExtra("note_path", note.path))
        }
        return rv
    }

    /** Returns the requested view type count from the current data source. */
    override fun getViewTypeCount(): Int = 1
    /** Returns item id from the current data source. */
    override fun getItemId(position: Int): Long = position.toLong()
    /** Reports whether stable ids is available in the current context. */
    override fun hasStableIds(): Boolean = false
    /** Returns loading view from the current data source. */
    override fun getLoadingView(): RemoteViews? = null
    /** Releases component resources when Android destroys this instance. */
    override fun onDestroy() {}
}
