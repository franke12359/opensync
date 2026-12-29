package com.opensync.foldersync

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.opensync.foldersync.files.ExplorerLocation
import com.opensync.foldersync.files.ExplorerRepository
import com.opensync.foldersync.provider.RemoteFile
import com.opensync.foldersync.ui.theme.OpenSyncTheme
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class MediaEntry(val uri: Uri, val isVideo: Boolean, val displayName: String)

private val IMAGE_EXTS = listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".heif")
private val VIDEO_EXTS = listOf(".mp4", ".mkv", ".webm", ".avi", ".mov", ".3gp", ".m4v", ".ts")

/**
 * Standalone full-screen viewer for images/videos handed to us via ACTION_VIEW, so OpenSync can be
 * a default picture/video player. Nothing but the picture is shown (no bars, no controls). For
 * file:// opens the folder is enumerated so a horizontal swipe jumps straight to the next item.
 */
class MediaViewActivity : AppCompatActivity() {
    /** Initializes the component and restores state provided by the Android lifecycle. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        hideSystemBars()

        // `media_path` lets OpenSync's own explorer open a file by path (enables folder-swipe without
        // exposing a file:// Uri across the activity boundary). Falls back to the ACTION_VIEW data Uri.
        val data: Uri? = intent?.data
            ?: intent?.getStringExtra("media_path")?.let { Uri.fromFile(File(it)) }
        if (data == null) { finish(); return }

        val downloadMarker = intent?.getStringExtra("media_download_marker")?.let(::File)
        val expectedSize = intent?.getLongExtra("media_expected_size", 0L) ?: 0L
        val remoteAccountId = intent?.takeIf { it.hasExtra("media_remote_account_id") }
            ?.getLongExtra("media_remote_account_id", -1L)?.takeIf { it >= 0L }
        val remoteRelPath = intent?.getStringExtra("media_remote_rel_path")
        val remoteName = intent?.getStringExtra("media_source_name")
        val isRemoteSource = remoteAccountId != null && !remoteRelPath.isNullOrBlank()
        val (items, startIndex) = if (downloadMarker != null || isRemoteSource) {
            val name = remoteName ?: data.lastPathSegment.orEmpty()
            listOf(MediaEntry(data, downloadMarker != null || isVideo(name), name)) to 0
        } else {
            buildPlaylist(data)
        }
        setContent {
            OpenSyncTheme {
                MediaSwiper(
                    items, startIndex, downloadMarker, expectedSize,
                    remoteAccountId.takeIf { isRemoteSource }, remoteRelPath.takeIf { isRemoteSource }
                )
            }
        }
    }

    /** Handles the window focus changed callback and updates the associated component state. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** Provides the hide system bars result required by the media view activity component. */
    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    /** Builds playlist from the supplied inputs. */
    private fun buildPlaylist(data: Uri): Pair<List<MediaEntry>, Int> {
        if (data.scheme == "file") {
            val file = File(data.path.orEmpty())
            val parent = file.parentFile
            if (parent != null && file.exists()) {
                val siblings = parent.listFiles()
                    ?.filter { it.isFile && (isImage(it.name) || isVideo(it.name)) }
                    ?.sortedBy { it.name.lowercase() }
                    .orEmpty()
                if (siblings.isNotEmpty()) {
                    val entries = siblings.map { MediaEntry(Uri.fromFile(it), isVideo(it.name), it.name) }
                    val idx = siblings.indexOfFirst { it.absolutePath == file.absolutePath }.coerceAtLeast(0)
                    return entries to idx
                }
            }
        }
        val mime = intent?.type ?: runCatching { contentResolver.getType(data) }.getOrNull()
        val video = if (mime != null) mime.startsWith("video/") else isVideo(data.toString())
        return listOf(MediaEntry(data, video, data.lastPathSegment?.substringAfterLast('/') ?: "")) to 0
    }
}

/** Reports whether image holds in the current context. */
private fun isImage(name: String) = name.lowercase().let { n -> IMAGE_EXTS.any { n.endsWith(it) } }
/** Reports whether video is true in the current context. */
private fun isVideo(name: String) = name.lowercase().let { n -> VIDEO_EXTS.any { n.endsWith(it) } }

/** Renders the media swiper UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun MediaSwiper(
    items: List<MediaEntry>,
    startIndex: Int,
    downloadMarker: File?,
    expectedSize: Long,
    remoteAccountId: Long?,
    initialRemoteRelPath: String?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(items) }
    var index by remember { mutableStateOf(startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))) }
    var remoteRelPath by remember { mutableStateOf(initialRemoteRelPath) }
    var showDeleteConfirmation by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showInfoDialog by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf(TextFieldValue("")) }
    var metadata by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    val item = entries.getOrNull(index)
    LaunchedEffect(showInfoDialog, item?.uri) {
        if (showInfoDialog && item != null) {
            metadata = withContext(Dispatchers.IO) { MediaMetadataReader.read(context, item.uri) }
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Preload the neighbours at display size (drawn invisibly under the current image) so the
        // first swipe shows the next picture instantly instead of a blank flash.
        for (i in intArrayOf(index - 1, index + 1)) {
            val nb = entries.getOrNull(i)
            if (nb != null && !nb.isVideo) {
                AsyncImage(
                    model = nb.uri,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().alpha(0f)
                )
            }
        }
        val current = item ?: return@Box
        val onPrev = { if (index > 0) index-- }
        val onNext = { if (index < entries.size - 1) index++ }
        if (current.isVideo) VideoPage(current.uri, onPrev, onNext, downloadMarker, expectedSize)
        else SwipeImage(current.uri, onPrev, onNext)
        RowActions(
            modifier = Modifier.align(androidx.compose.ui.Alignment.TopCenter)
                .fillMaxWidth(0.9f)
                .padding(top = 16.dp),
            onBack = { (context as? Activity)?.finish() },
            onDelete = { showDeleteConfirmation = true },
            onRename = {
                val currentName = if (remoteAccountId != null) {
                    remoteRelPath?.substringAfterLast('/') ?: current.displayName
                } else {
                    current.displayName
                }
                val extensionStart = currentName.lastIndexOf('.')
                    .takeIf { it > 0 && it < currentName.lastIndex }
                    ?: currentName.length
                renameText = TextFieldValue(currentName, selection = TextRange(0, extensionStart))
                showRenameDialog = true
            },
            onInfo = { metadata = null; showInfoDialog = true }
        )

        if (showDeleteConfirmation) {
            AlertDialog(
                onDismissRequest = { showDeleteConfirmation = false },
                title = { Text(stringResource(R.string.gallery_delete_media_confirm, stringResource(if (current.isVideo) R.string.gallery_video else R.string.gallery_photo))) },
                text = { Text(stringResource(R.string.cannot_undo)) },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            val success = runCatching {
                                if (remoteAccountId != null && remoteRelPath != null) {
                                    deleteRemoteMedia(context, remoteAccountId, remoteRelPath!!)
                                    true
                                } else {
                                    deleteMedia(context, current.uri)
                                }
                            }.getOrElse {
                                Toast.makeText(context, context.getString(R.string.cannot_delete), Toast.LENGTH_SHORT).show()
                                false
                            }
                            if (success) {
                                entries = entries.filterIndexed { itemIndex, _ -> itemIndex != index }
                                if (entries.isEmpty()) (context as? Activity)?.finish()
                                else index = index.coerceAtMost(entries.lastIndex)
                            }
                            showDeleteConfirmation = false
                        }
                    }) { Text(stringResource(R.string.delete)) }
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteConfirmation = false }) { Text(stringResource(R.string.cancel)) }
                }
            )
        }

        if (showRenameDialog) {
            AlertDialog(
                onDismissRequest = { showRenameDialog = false },
                title = { Text(stringResource(R.string.rename)) },
                text = {
                    OutlinedTextField(
                        value = renameText,
                        onValueChange = { renameText = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val newName = renameText.text.trim()
                        if (!isValidMediaName(newName)) {
                            Toast.makeText(context, context.getString(R.string.media_viewer_invalid_name), Toast.LENGTH_SHORT).show()
                        } else if (newName == current.displayName) {
                            showRenameDialog = false
                        } else {
                            scope.launch {
                                val renamedUri = runCatching {
                                    if (remoteAccountId != null && remoteRelPath != null) {
                                        renameRemoteMedia(context, remoteAccountId, remoteRelPath!!, newName)
                                        null
                                    } else {
                                        renameMedia(context, current.uri, newName)
                                    }
                                }.getOrElse {
                                    Toast.makeText(context, context.getString(R.string.cannot_rename), Toast.LENGTH_SHORT).show()
                                    return@launch
                                }
                                val updated = current.copy(uri = renamedUri ?: current.uri, displayName = newName)
                                entries = entries.toMutableList().also { it[index] = updated }
                                remoteRelPath = remoteRelPath?.let { old -> old.substringBeforeLast('/', "").let { parent -> if (parent.isEmpty()) newName else "$parent/$newName" } }
                                showRenameDialog = false
                            }
                        }
                    }, enabled = renameText.text.isNotBlank()) { Text(stringResource(R.string.rename)) }
                },
                dismissButton = {
                    TextButton(onClick = { showRenameDialog = false }) { Text(stringResource(R.string.cancel)) }
                }
            )
        }

        if (showInfoDialog) {
            AlertDialog(
                onDismissRequest = { showInfoDialog = false },
                title = { Text(stringResource(R.string.media_viewer_info_title)) },
                text = {
                    Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                        Text(current.displayName)
                        when {
                            metadata == null -> Text(stringResource(R.string.media_viewer_metadata_loading), Modifier.padding(top = 8.dp))
                            metadata!!.isEmpty() -> Text(stringResource(R.string.media_viewer_no_metadata), Modifier.padding(top = 8.dp))
                            else -> metadata!!.forEach { (name, value) ->
                                Text("$name: $value", Modifier.padding(top = 6.dp))
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showInfoDialog = false }) { Text(stringResource(R.string.close)) }
                }
            )
        }
    }
}

@Composable
private fun RowActions(
    modifier: Modifier,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    onRename: () -> Unit,
    onInfo: () -> Unit
) {
    androidx.compose.foundation.layout.Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Color.White)
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape)) {
            Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.delete), tint = Color.White)
        }
        IconButton(onClick = onRename, modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape)) {
            Icon(Icons.Filled.DriveFileRenameOutline, contentDescription = stringResource(R.string.rename), tint = Color.White)
        }
        IconButton(onClick = onInfo, modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape)) {
            Icon(Icons.Filled.Info, contentDescription = stringResource(R.string.details), tint = Color.White)
        }
    }
}

private fun isValidMediaName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name

private fun deleteMedia(context: Context, uri: Uri): Boolean = when (uri.scheme) {
    "file" -> File(uri.path.orEmpty()).delete()
    "content" -> context.contentResolver.delete(uri, null, null) > 0
    else -> false
}

private fun renameMedia(context: Context, uri: Uri, newName: String): Uri = when (uri.scheme) {
    "file" -> {
        val source = File(uri.path.orEmpty())
        val target = File(source.parentFile ?: throw IllegalStateException("No parent directory"), newName)
        check(!target.exists()) { "Target already exists" }
        check(source.renameTo(target)) { "Rename failed" }
        Uri.fromFile(target)
    }
    "content" -> DocumentsContract.renameDocument(context.contentResolver, uri, newName)
        ?: throw IllegalStateException("Rename is not supported")
    else -> throw IllegalStateException("Unsupported URI")
}

private suspend fun renameRemoteMedia(context: Context, accountId: Long, relPath: String, newName: String) {
    withRemoteRepository(context, accountId) { repository ->
        val sourceName = relPath.substringAfterLast('/')
        val parent = relPath.substringBeforeLast('/', "")
        check(repository.list(parent).none { it.name == newName }) { "Target already exists" }
        repository.rename(RemoteFile(relPath, sourceName, false, 0L, 0L), newName)
    }
}

private suspend fun deleteRemoteMedia(context: Context, accountId: Long, relPath: String) {
    withRemoteRepository(context, accountId) { repository ->
        val sourceName = relPath.substringAfterLast('/')
        repository.delete(listOf(RemoteFile(relPath, sourceName, false, 0L, 0L)))
    }
}

private suspend fun <T> withRemoteRepository(
    context: Context,
    accountId: Long,
    operation: suspend (ExplorerRepository) -> T
): T {
    val repository = ExplorerRepository(context.applicationContext)
    try {
        repository.setLocation(ExplorerLocation.Remote(accountId))
        return operation(repository)
    } finally {
        repository.release()
    }
}

/** Full-screen image with pinch/double-tap zoom; a horizontal swipe switches item instantly (no animation). */
@Composable
private fun SwipeImage(uri: Uri, onPrev: () -> Unit, onNext: () -> Unit) {
    var scale by remember(uri) { mutableStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }
    val context = LocalContext.current
    AsyncImage(
        model = remember(uri) { ImageRequest.Builder(context).data(uri).crossfade(false).build() },
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(uri) {
                detectTapGestures(onDoubleTap = {
                    if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                })
            }
            .pointerInput(uri) {
                awaitEachGesture {
                    val slop = viewConfiguration.touchSlop
                    awaitFirstDown(requireUnconsumed = false)
                    var dx = 0f
                    var dy = 0f
                    var zoomed = false
                    // Consume nothing until the finger passes touch slop: this handler runs before
                    // detectTapGestures on the Main pass, and a consumed move cancels the tap — so
                    // eager consumption would swallow double-taps that carry a little jitter.
                    var dragging = false
                    do {
                        val event = awaitPointerEvent()
                        val multiTouch = event.changes.count { it.pressed } > 1
                        val pan = event.calculatePan()
                        dx += pan.x; dy += pan.y
                        if (!dragging && (multiTouch || abs(dx) > slop || abs(dy) > slop)) dragging = true
                        if (multiTouch || scale > 1f) {
                            if (dragging) {
                                zoomed = true
                                scale = (scale * event.calculateZoom()).coerceIn(1f, 6f)
                                offset = if (scale > 1f) offset + pan else Offset.Zero
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } else {
                            if (dragging && abs(dx) > abs(dy)) {
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                    if (!zoomed && scale <= 1f && dragging && abs(dx) > abs(dy)) {
                        val threshold = size.width * 0.15f
                        if (dx <= -threshold) onNext() else if (dx >= threshold) onPrev()
                    }
                }
            }
            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y)
    )
}

/** Renders the video page UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
@UnstableApi
private fun VideoPage(
    uri: Uri,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    downloadMarker: File?,
    expectedSize: Long
) {
    val context = LocalContext.current
    val exo = remember(uri, downloadMarker, expectedSize) {
        ExoPlayer.Builder(context).build().apply {
            if (downloadMarker == null) {
                setMediaItem(MediaItem.fromUri(uri))
            } else {
                val file = File(uri.path.orEmpty())
                val dataSourceFactory = DataSource.Factory {
                    GrowingFileDataSource(file, downloadMarker, expectedSize)
                }
                setMediaSource(
                    ProgressiveMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(MediaItem.fromUri(uri))
                )
            }
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(uri, downloadMarker, expectedSize) { onDispose { exo.release() } }
    Box(Modifier.fillMaxSize().horizontalSwipe(uri, onPrev, onNext)) {
        AndroidView(
            factory = { ctx -> PlayerView(ctx).apply { player = exo } },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/**
 * Detects a horizontal swipe on the Initial pointer pass and consumes it, so a swipe changes item
 * while taps still reach the video's play/pause controls underneath.
 */
private fun Modifier.horizontalSwipe(key: Any, onPrev: () -> Unit, onNext: () -> Unit): Modifier =
    pointerInput(key) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var dx = 0f
            var dy = 0f
            var claimed = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pan = event.calculatePan()
                dx += pan.x; dy += pan.y
                if (!claimed && abs(dx) > slop && abs(dx) > abs(dy)) claimed = true
                if (claimed) event.changes.forEach { if (it.positionChanged()) it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            if (claimed) {
                val threshold = size.width * 0.15f
                if (dx <= -threshold) onNext() else if (dx >= threshold) onPrev()
            }
        }
    }
