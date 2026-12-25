package com.opensync.foldersync.videoedit

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoFilter
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opensync.foldersync.CloudOrigin
import com.opensync.foldersync.R
import com.opensync.foldersync.CropPanel
import com.opensync.foldersync.EDITOR_BG
import com.opensync.foldersync.EDITOR_PANEL_BG
import com.opensync.foldersync.EditHistory
import com.opensync.foldersync.EditorToolBar
import com.opensync.foldersync.FilterPanel
import com.opensync.foldersync.SaveProgress
import com.opensync.foldersync.SavedEdit
import com.opensync.foldersync.UploadStatus
import com.opensync.foldersync.TonePanel
import com.opensync.foldersync.UploadFailedDialog
import com.opensync.foldersync.UploadProgressBar
import com.opensync.foldersync.autoTone
import com.opensync.foldersync.centeredCrop
import com.opensync.foldersync.cloudOrigin
import com.opensync.foldersync.isInAppStorage
import com.opensync.foldersync.openedByThisApp
import com.opensync.foldersync.CropOverlay
import com.opensync.foldersync.ui.theme.OpenSyncTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A video editor modelled on the Samsung Gallery one, sharing its look tools with
 * [com.opensync.foldersync.PhotoEditorActivity]:
 * - Trim with a filmstrip; Transform (crop, aspect ratios, straighten, rotate, flip)
 * - Filters with intensity; Tone (brightness, exposure, contrast, highlights, shadows,
 *   saturation, warmth, tint, sharpness, vignette, and Auto)
 * - Decorate: text, emoji stickers and freehand drawing
 * - Speed (¼× – 4×); Audio: the video's own volume and background music
 * - Undo/redo, capture the current frame as a photo, save as MP4 (copy or overwrite, choice of
 *   resolution) or as an animated GIF.
 * The preview plays through Media3's effect pipeline with the same effects the save uses.
 * Reachable internally (edit_path extra) and as a system video editor (ACTION_EDIT). A video the
 * gallery downloaded from one of the user's accounts is saved back to that account (EditUpload.kt).
 */
class VideoEditorActivity : AppCompatActivity() {
    /** Initializes the component and restores state provided by the Android lifecycle. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Paths and accounts are only taken from OpenSync itself, never from another app's request.
        val uri = intent?.data
            ?: intent?.getStringExtra("edit_path")?.takeIf { openedByThisApp }?.let { Uri.fromFile(File(it)) }
        if (uri == null) { finish(); return }
        val cloud = cloudOrigin()
        setContent {
            OpenSyncTheme {
                VideoEditorScreen(uri = uri, cloud = cloud, onSaved = { setResult(Activity.RESULT_OK) }, onClose = { finish() })
            }
        }
    }
}

private enum class VideoTool(val icon: ImageVector) {
    TRIM(Icons.Filled.ContentCut),
    TRANSFORM(Icons.Filled.Crop),
    FILTERS(Icons.Filled.PhotoFilter),
    TONE(Icons.Filled.Tune),
    DECORATE(Icons.Filled.EmojiEmotions),
    SPEED(Icons.Filled.Speed),
    AUDIO(Icons.Filled.MusicNote)
}

private const val MIN_TRIM_MS = 500L
private const val SCRUB_SEEK_INTERVAL_MS = 80L

/** Renders the video editor screen UI from its current state and forwards user actions to the relevant callbacks. */
@OptIn(UnstableApi::class)
@Composable
private fun VideoEditorScreen(uri: Uri, cloud: CloudOrigin?, onSaved: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val metaResult by produceState<Result<VideoMeta>?>(initialValue = null, uri) {
        value = withContext(Dispatchers.IO) { runCatching { readVideoMeta(context, uri) } }
    }
    val meta = metaResult?.getOrNull()
    val frames by produceState(initialValue = emptyList<Bitmap>(), meta) {
        meta?.let { m -> value = withContext(Dispatchers.IO) { runCatching { readFrames(context, uri, m.durationMs) }.getOrDefault(emptyList()) } }
    }
    val thumb = frames.getOrNull(frames.size / 2)

    // Edits + undo history. Every change goes through update() so it can be undone.
    var edits by remember { mutableStateOf(VideoEdits()) }
    val history = remember { EditHistory<VideoEdits>() }
    var historyVersion by remember { mutableIntStateOf(0) }
    /** Updates the current value and publishes the resulting state. */
    fun update(new: VideoEdits, key: Any? = null) {
        if (new == edits) return
        history.record(edits, key)
        edits = new
        historyVersion++
    }

    var tool by remember { mutableStateOf(VideoTool.TRIM) }
    var aspect by remember { mutableStateOf<Float?>(null) }
    var toneIndex by remember { mutableIntStateOf(0) }
    var decorateMode by remember { mutableStateOf(DecorateMode.TEXT) }
    var selectedDecoration by remember { mutableStateOf<Long?>(null) }
    var drawColor by remember { mutableIntStateOf(DECO_COLORS[2]) }
    var drawWidth by remember { mutableStateOf(0.012f) }
    var textDialog by remember { mutableStateOf<TextDecoration?>(null) }
    var showTextDialog by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var uploading by remember { mutableStateOf(false) }
    var upload by remember { mutableStateOf<UploadStatus?>(null) } // null while still connecting
    var uploadFailure by remember { mutableStateOf<Pair<SavedEdit, Boolean>?>(null) } // and whether to close after
    var showSave by remember { mutableStateOf(false) }
    var resolution by remember { mutableStateOf(RESOLUTIONS.first()) }
    var playing by remember { mutableStateOf(false) }
    // Read only by the small composables that show it, so the playhead doesn't recompose everything.
    val position = remember { mutableLongStateOf(0L) }
    val textureView = remember { arrayOfNulls<TextureView>(1) }

    val durationMs = meta?.durationMs ?: 0L
    val trimStart = edits.trimStartMs
    val trimEnd = edits.trimEndMs ?: durationMs
    val cropping = tool == VideoTool.TRANSFORM
    val canOverwrite = remember(uri) { canOverwrite(context, uri, cloud) }
    val inAppStorage = remember(uri) { isInAppStorage(context, uri) }

    // The preview player. Effects must be set before prepare() to build the effect pipeline;
    // after that they can be swapped live.
    val toneEffect = remember { ToneEffect(ToneParams.from(edits.color, edits.tone)) }
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            setVideoEffects(listOf<Effect>(toneEffect))
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_OFF
            prepare()
        }
    }
    val musicPlayer = remember { ExoPlayer.Builder(context).build().apply { repeatMode = Player.REPEAT_MODE_ONE } }
    DisposableEffect(Unit) {
        onDispose {
            player.release()
            musicPlayer.release()
        }
    }

    // Pause when the app goes to the background.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) player.pause() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Keep the screen on while a (possibly long) export runs, and don't let Back abandon it.
    val view = LocalView.current
    DisposableEffect(saving) {
        view.keepScreenOn = saving
        onDispose { view.keepScreenOn = false }
    }
    BackHandler(enabled = saving) {}

    // While paused nothing is drawn — re-seek in place so an edit shows on the current frame.
    fun redraw() {
        if (!player.isPlaying) player.seekTo(player.currentPosition)
    }

    // Look changes are picked up by the running shader; only the paused-frame redraw is debounced.
    LaunchedEffect(edits.color, edits.tone) {
        toneEffect.params = ToneParams.from(edits.color, edits.tone)
        delay(60)
        redraw()
    }
    // Geometry changes rebuild the effect chain, so wait for a slider to settle first.
    LaunchedEffect(edits.rotation, edits.flipH, edits.flipV, edits.straighten, if (cropping) null else edits.crop) {
        delay(120)
        // While transforming, show the whole frame under the crop box (like the photo editor).
        player.setVideoEffects(geometryEffects(edits, includeCrop = !cropping) + toneEffect)
        redraw()
    }
    LaunchedEffect(edits.volume) { player.volume = edits.volume }
    LaunchedEffect(edits.speed) { player.setPlaybackSpeed(edits.speed) }

    // Background music preview, started from the matching point whenever the video plays.
    val musicUri = edits.music?.uri
    LaunchedEffect(musicUri) {
        musicPlayer.stop()
        musicPlayer.clearMediaItems()
        if (musicUri != null) {
            musicPlayer.setMediaItem(MediaItem.fromUri(musicUri))
            musicPlayer.prepare()
        }
    }
    LaunchedEffect(edits.music?.volume) { musicPlayer.volume = edits.music?.volume ?: 0f }
    LaunchedEffect(playing, musicUri) {
        if (playing && musicUri != null) {
            val offset = ((player.currentPosition - trimStart).coerceAtLeast(0L) / edits.speed).toLong()
            val d = musicPlayer.duration
            musicPlayer.seekTo(if (d > 0) offset % d else offset)
            musicPlayer.play()
        } else {
            musicPlayer.pause()
        }
    }

    // Scrubbing: seek at most every SCRUB_SEEK_INTERVAL_MS while the finger moves, exactly on release.
    val scrub = remember { longArrayOf(0L, -1L) } // [last seek time, pending position]

    // Track the playhead and keep playback inside the trimmed range.
    val trimStartState = rememberUpdatedState(trimStart)
    val trimEndState = rememberUpdatedState(trimEnd)
    LaunchedEffect(player) {
        while (isActive) {
            val p = player.currentPosition
            if (player.isPlaying && trimEndState.value > 0 && p >= trimEndState.value) {
                player.pause()
                player.seekTo(trimStartState.value)
            }
            if (scrub[1] < 0) position.longValue = player.currentPosition // else the scrub owns it
            playing = player.isPlaying
            delay(30)
        }
    }

    /** Provides the scrub to result required by the video editor activity component. */
    fun scrubTo(ms: Long) {
        player.pause()
        position.longValue = ms
        val now = SystemClock.uptimeMillis()
        if (now - scrub[0] >= SCRUB_SEEK_INTERVAL_MS) {
            player.seekTo(ms)
            scrub[0] = now
            scrub[1] = -1L
        } else {
            scrub[1] = ms
        }
    }
    /** Produces scrub end for the video editor workflow. */
    fun scrubEnd() {
        if (scrub[1] >= 0) player.seekTo(scrub[1])
        scrub[1] = -1L
    }

    /** Toggles whether play is enabled and updates dependent state. */
    fun togglePlay() {
        if (player.isPlaying) {
            player.pause()
        } else {
            val p = player.currentPosition
            if (p < trimStart || p >= trimEnd - 100 || player.playbackState == Player.STATE_ENDED) player.seekTo(trimStart)
            player.play()
        }
    }

    /** Provides the run save result required by the video editor activity component. */
    fun runSave(whatRes: Int, closeAfter: Boolean, block: suspend () -> SavedEdit) {
        showSave = false
        saving = true
        progress = 0
        uploading = false
        upload = null
        // Free the preview's decoder for the export; many devices only have a couple.
        player.pause()
        player.stop()
        musicPlayer.pause()
        scope.launch {
            val result = try {
                Result.success(block())
            } catch (e: CancellationException) {
                throw e // the editor was closed; nothing to report
            } catch (e: Throwable) {
                Result.failure(e)
            }
            saving = false
            result.onSuccess { saved ->
                onSaved()
                if (saved.uploadError != null) {
                    uploadFailure = saved to closeAfter // closes (if it was going to) once the user has read it
                    if (!closeAfter) player.prepare()
                } else {
                    Toast.makeText(
                        context,
                        saved.message(context.getString(whatRes), cloud) { id, args ->
                            context.getString(id, *args.toTypedArray())
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                    if (closeAfter) onClose() else player.prepare()
                }
            }.onFailure {
                Toast.makeText(context, context.getString(R.string.media_save_failed, it.message.orEmpty()), Toast.LENGTH_LONG).show()
                player.prepare()
            }
        }
    }

    /** Persists video for later use. */
    fun saveVideo(overwrite: Boolean) {
        val m = meta ?: return
        val e = edits
        val res = resolution
        runSave(if (overwrite) R.string.media_video else R.string.copy, closeAfter = true) {
            saveEditedVideo(
                context, uri, e, m, res, overwrite, cloud,
                onProgress = { progress = it },
                onUploading = { uploading = true },
                onUploadProgress = { upload = it }
            )
        }
    }

    /** Persists gif for later use. */
    fun saveGif() {
        val m = meta ?: return
        val e = edits
        runSave(R.string.media_gif, closeAfter = false) {
            saveEditedGif(
                context, uri, e, m, cloud,
                onProgress = { progress = it; if (cloud != null && it >= 100) uploading = true },
                onUploadProgress = { upload = it }
            )
        }
    }

    /** Provides the capture result required by the video editor activity component. */
    fun capture() {
        val tv = textureView[0] ?: return
        player.pause()
        val shot = tv.bitmap ?: return
        val bmp = shot.copy(Bitmap.Config.ARGB_8888, true)
        if (shot !== bmp) shot.recycle()
        DecorationRenderer.draw(android.graphics.Canvas(bmp), bmp.width.toFloat(), bmp.height.toFloat(), edits.decorations, edits.strokes)
        scope.launch {
            runCatching { saveFrameCapture(context, uri, cloud, bmp) }
                .onSuccess {
                    onSaved()
                    if (it.uploadError != null) uploadFailure = it to false
                    else Toast.makeText(
                        context,
                        it.message(context.getString(R.string.media_frame), cloud) { id, args ->
                            context.getString(id, *args.toTypedArray())
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .onFailure {
                    Toast.makeText(
                        context, context.getString(R.string.media_frame_save_failed, it.message.orEmpty()), Toast.LENGTH_LONG
                    ).show()
                }
            bmp.recycle()
        }
    }

    val musicPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            val name = runCatching {
                context.contentResolver.query(picked, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: context.getString(R.string.media_music)
            update(edits.copy(music = MusicTrack(picked.toString(), name, edits.music?.volume ?: 0.8f)))
        }
    }

    // background before systemBarsPadding: dark fills behind the bars, content is inset off them.
    Column(Modifier.fillMaxSize().background(EDITOR_BG).systemBarsPadding()) {
        // Top bar
        val canUndo = historyVersion >= 0 && history.canUndo
        val canRedo = historyVersion >= 0 && history.canRedo
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose, enabled = !saving) {
                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White)
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { history.undo(edits)?.let { edits = it; historyVersion++ } }, enabled = canUndo && !saving) {
                Icon(Icons.AutoMirrored.Filled.Undo, stringResource(R.string.undo), tint = if (canUndo) Color.White else Color.Gray)
            }
            IconButton(onClick = { history.redo(edits)?.let { edits = it; historyVersion++ } }, enabled = canRedo && !saving) {
                Icon(Icons.AutoMirrored.Filled.Redo, stringResource(R.string.redo), tint = if (canRedo) Color.White else Color.Gray)
            }
            IconButton(onClick = { capture() }, enabled = meta != null && !saving && !cropping) {
                Icon(Icons.Filled.PhotoCamera, stringResource(R.string.media_capture_frame), tint = if (meta != null && !cropping) Color.White else Color.Gray)
            }
            IconButton(onClick = { update(VideoEdits()); aspect = null; selectedDecoration = null }, enabled = edits.modified && !saving) {
                Icon(Icons.Filled.Refresh, stringResource(R.string.media_revert_edits), tint = if (edits.modified) Color.White else Color.Gray)
            }
            TextButton(onClick = { showSave = true }, enabled = edits.modified && !saving && meta != null) {
                Icon(Icons.Filled.Save, null, tint = if (edits.modified) Color.White else Color.Gray)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.save), color = if (edits.modified) Color.White else Color.Gray)
            }
        }

        // Preview
        Box(Modifier.weight(1f).fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
            when {
                metaResult == null -> CircularProgressIndicator(color = Color.White)
                meta == null -> Text(stringResource(R.string.media_open_video_failed), color = Color(0xFFBBBBBB))
                else -> {
                    val (tw, th) = transformedSize(meta, edits)
                    val frameAspect = if (cropping) tw / th else (tw * edits.crop.width) / (th * edits.crop.height)
                    Box(Modifier.aspectRatio(frameAspect.coerceIn(0.05f, 20f))) {
                        AndroidView(
                            factory = { ctx ->
                                TextureView(ctx).also {
                                    textureView[0] = it
                                    player.setVideoTextureView(it)
                                }
                            },
                            onRelease = {
                                player.clearVideoTextureView(it)
                                textureView[0] = null
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                        if (cropping) {
                            CropOverlay(
                                imageAspect = frameAspect,
                                crop = edits.crop,
                                aspect = aspect,
                                onCrop = { update(edits.copy(crop = it), "crop") }
                            )
                        } else {
                            // Decorations belong to the finished (cropped) frame, so they're hidden while cropping.
                            DecorationLayer(
                                decorations = edits.decorations,
                                strokes = edits.strokes,
                                mode = if (tool == VideoTool.DECORATE) decorateMode else null,
                                selectedId = selectedDecoration,
                                drawColor = drawColor,
                                drawWidth = drawWidth,
                                onSelect = { selectedDecoration = it },
                                onUpdate = { d -> update(edits.copy(decorations = edits.decorations.map { if (it.id == d.id) d else it }), "deco:${d.id}") },
                                // One key per stroke: a stroke is one undo step, the next is another.
                                onStrokes = { update(edits.copy(strokes = it), "stroke:${it.size}") }
                            )
                            if (tool != VideoTool.DECORATE) {
                                Box(
                                    Modifier.fillMaxSize().clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                    ) { togglePlay() }
                                )
                            }
                        }
                    }
                }
            }
            if (saving) {
                // Swallows touches so nothing can be edited mid-save.
                Box(
                    Modifier.fillMaxSize().background(Color(0x99000000))
                        .pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume() } },
                    contentAlignment = Alignment.Center
                ) {
                    if (uploading) UploadProgressBar(cloud, upload)
                    else SaveProgress(stringResource(R.string.saving_ellipsis), progress / 100f, "$progress%")
                }
            }
        }

        // Play / position / sound
        if (meta != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { togglePlay() }, enabled = !saving) {
                    Icon(
                        if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        stringResource(if (playing) R.string.media_pause else R.string.media_play),
                        tint = Color.White
                    )
                }
                PlayheadLabel(position, trimStart, trimEnd, edits.speed)
                Spacer(Modifier.weight(1f))
                if (meta.hasAudio) {
                    val muted = edits.volume <= 0f
                    IconButton(onClick = { update(edits.copy(volume = if (muted) 1f else 0f)) }, enabled = !saving) {
                        Icon(
                            if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            stringResource(if (muted) R.string.media_sound_removed else R.string.media_remove_sound),
                            tint = if (muted) MaterialTheme.colorScheme.primary else Color.White
                        )
                    }
                }
            }
        }

        // Tool panel
        Column(Modifier.fillMaxWidth().background(EDITOR_PANEL_BG).padding(bottom = 4.dp)) {
            when (tool) {
                VideoTool.TRIM -> TrimPanel(
                    frames = frames,
                    durationMs = durationMs,
                    startMs = trimStart,
                    endMs = trimEnd,
                    position = position,
                    onTrim = { s, e, movingStart ->
                        update(edits.copy(trimStartMs = s, trimEndMs = e.takeIf { it < durationMs }), if (movingStart) "trimStart" else "trimEnd")
                        scrubTo(if (movingStart) s else e)
                    },
                    onSeek = { scrubTo(it) },
                    onGestureEnd = { scrubEnd() }
                )
                VideoTool.TRANSFORM -> CropPanel(
                    aspect = aspect,
                    straighten = edits.straighten,
                    onAspect = { r ->
                        aspect = r
                        val ia = meta?.let { transformedSize(it, edits).let { (w, h) -> w / h } } ?: 1f
                        update(edits.copy(crop = centeredCrop(ia, r)))
                    },
                    onStraighten = { update(edits.copy(straighten = it), "straighten") },
                    onRotateLeft = { update(edits.copy(rotation = (edits.rotation + 3) % 4)) },
                    onRotateRight = { update(edits.copy(rotation = (edits.rotation + 1) % 4)) },
                    onFlipH = { update(edits.copy(flipH = !edits.flipH)) },
                    onFlipV = { update(edits.copy(flipV = !edits.flipV)) }
                )
                VideoTool.FILTERS -> FilterPanel(
                    thumb = thumb,
                    selected = edits.color.filter,
                    strength = edits.color.filterStrength,
                    onSelect = { update(edits.copy(color = edits.color.copy(filter = it, filterStrength = 1f))) },
                    onStrength = { update(edits.copy(color = edits.color.copy(filterStrength = it)), "filterStrength") }
                )
                VideoTool.TONE -> TonePanel(
                    color = edits.color,
                    tone = edits.tone,
                    selected = toneIndex,
                    onSelect = { toneIndex = it },
                    onChange = { c, t -> update(edits.copy(color = c, tone = t), "tone:$toneIndex") },
                    onAuto = {
                        thumb?.let { f ->
                            val (c, t) = autoTone(f, edits.color, edits.tone)
                            update(edits.copy(color = c, tone = t))
                        }
                    }
                )
                VideoTool.DECORATE -> DecoratePanel(
                    mode = decorateMode,
                    selected = edits.decorations.firstOrNull { it.id == selectedDecoration },
                    drawColor = drawColor,
                    drawWidth = drawWidth,
                    hasStrokes = edits.strokes.isNotEmpty(),
                    onMode = { decorateMode = it; selectedDecoration = null },
                    onAddText = { textDialog = null; showTextDialog = true },
                    onEditText = { textDialog = it; showTextDialog = true },
                    onAddSticker = { e ->
                        val s = StickerDecoration(id = System.nanoTime(), emoji = e)
                        update(edits.copy(decorations = edits.decorations + s))
                        selectedDecoration = s.id
                    },
                    onUpdate = { d -> update(edits.copy(decorations = edits.decorations.map { if (it.id == d.id) d else it }), "deco:${d.id}") },
                    onDelete = { d ->
                        update(edits.copy(decorations = edits.decorations.filterNot { it.id == d.id }))
                        selectedDecoration = null
                    },
                    onDrawColor = { drawColor = it },
                    onDrawWidth = { drawWidth = it },
                    onUndoStroke = { update(edits.copy(strokes = edits.strokes.dropLast(1))) },
                    onClearStrokes = { update(edits.copy(strokes = emptyList())) }
                )
                VideoTool.SPEED -> SpeedPanel(edits.speed, trimEnd - trimStart) { update(edits.copy(speed = it)) }
                VideoTool.AUDIO -> AudioPanel(
                    hasAudio = meta?.hasAudio == true,
                    volume = edits.volume,
                    music = edits.music,
                    onVolume = { update(edits.copy(volume = it), "volume") },
                    onPickMusic = { musicPicker.launch(arrayOf("audio/*")) },
                    onMusicVolume = { v -> edits.music?.let { update(edits.copy(music = it.copy(volume = v)), "musicVolume") } },
                    onRemoveMusic = { update(edits.copy(music = null)) }
                )
            }
            EditorToolBar(
                VideoTool.entries,
                tool,
                { selected ->
                    stringResource(
                        when (selected) {
                            VideoTool.TRIM -> R.string.media_trim
                            VideoTool.TRANSFORM -> R.string.media_transform
                            VideoTool.FILTERS -> R.string.media_filters
                            VideoTool.TONE -> R.string.media_tone
                            VideoTool.DECORATE -> R.string.media_decorate
                            VideoTool.SPEED -> R.string.media_speed
                            VideoTool.AUDIO -> R.string.media_audio
                        }
                    )
                },
                { it.icon }
            ) {
                tool = it
                selectedDecoration = null
            }
        }
    }

    if (showTextDialog) {
        val editing = textDialog
        TextDecorationDialog(
            initial = editing,
            onDismiss = { showTextDialog = false },
            onConfirm = { text, color, style ->
                showTextDialog = false
                if (editing == null) {
                    val t = TextDecoration(id = System.nanoTime(), text = text, color = color, style = style)
                    update(edits.copy(decorations = edits.decorations + t))
                    selectedDecoration = t.id
                } else {
                    val t = editing.copy(text = text, color = color, style = style)
                    update(edits.copy(decorations = edits.decorations.map { if (it.id == t.id) t else it }))
                }
            }
        )
    }

    uploadFailure?.let { (saved, closeAfter) ->
        UploadFailedDialog(cloud, saved) { uploadFailure = null; if (closeAfter) onClose() }
    }

    if (showSave && meta != null) {
        val edited = editedSize(meta, edits)
        val options = RESOLUTIONS.filter { it.shortSide == null || it.shortSide < min(edited.first, edited.second) }
        AlertDialog(
            onDismissRequest = { showSave = false },
            title = { Text(stringResource(R.string.media_save_video_title)) },
            text = {
                Column {
                    Text(
                        when {
                            cloud != null && canOverwrite ->
                                context.getString(R.string.media_video_cloud_overwrite, cloud.accountName)
                            cloud != null -> context.getString(R.string.media_video_cloud_new_mp4, cloud.accountName)
                            canOverwrite -> context.getString(R.string.media_video_overwrite_or_copy)
                            inAppStorage -> context.getString(R.string.media_video_downloaded)
                            else -> context.getString(R.string.media_video_new_mp4)
                        }
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.media_resolution), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        options.forEach { r ->
                            val sel = r == resolution
                            val size = outputSize(edited, r)
                            Column(
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .background(if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { resolution = r }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    if (r.shortSide == null) stringResource(R.string.media_original) else r.label,
                                    fontSize = 13.sp
                                )
                                Text("${size.first}×${size.second}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { saveGif() }) { Text(stringResource(R.string.media_save_gif_instead)) }
                }
            },
            confirmButton = {
                TextButton(onClick = { saveVideo(false) }) { Text(stringResource(R.string.media_save_copy)) }
            },
            dismissButton = {
                if (canOverwrite) TextButton(onClick = { saveVideo(true) }) {
                    Text(stringResource(R.string.media_overwrite))
                }
                else TextButton(onClick = { showSave = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}

/** Renders the playhead label UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun PlayheadLabel(position: MutableLongState, trimStart: Long, trimEnd: Long, speed: Float) {
    val pos = ((position.longValue - trimStart) / speed).toLong()
    val len = ((trimEnd - trimStart) / speed).toLong()
    Text("${formatTime(pos)} / ${formatTime(len)}", color = Color(0xFFDDDDDD), fontSize = 13.sp)
}

/** Renders the trim panel UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun TrimPanel(
    frames: List<Bitmap>,
    durationMs: Long,
    startMs: Long,
    endMs: Long,
    position: MutableLongState,
    onTrim: (startMs: Long, endMs: Long, movingStart: Boolean) -> Unit,
    onSeek: (Long) -> Unit,
    onGestureEnd: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        TrimTimeline(frames, durationMs, startMs, endMs, position, onTrim, onSeek, onGestureEnd)
        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text(stringResource(R.string.media_trim_start, formatTime(startMs)), color = Color(0xFF999999), fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.media_trim_length, formatTime(endMs - startMs)), color = Color(0xFFDDDDDD), fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.media_trim_end, formatTime(endMs)), color = Color(0xFF999999), fontSize = 12.sp)
        }
    }
}

/** Filmstrip with draggable start/end handles; tap or drag between them to scrub. */
@Composable
private fun TrimTimeline(
    frames: List<Bitmap>,
    durationMs: Long,
    startMs: Long,
    endMs: Long,
    position: MutableLongState,
    onTrim: (startMs: Long, endMs: Long, movingStart: Boolean) -> Unit,
    onSeek: (Long) -> Unit,
    onGestureEnd: () -> Unit
) {
    val start by rememberUpdatedState(startMs)
    val end by rememberUpdatedState(endMs)
    val trim by rememberUpdatedState(onTrim)
    val seek by rememberUpdatedState(onSeek)
    val gestureEnd by rememberUpdatedState(onGestureEnd)
    val accent = MaterialTheme.colorScheme.primary

    Box(Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF2A2A30))) {
        Row(Modifier.fillMaxSize()) {
            frames.forEach {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.weight(1f).fillMaxHeight()
                )
            }
        }
        Canvas(
            Modifier.fillMaxSize().pointerInput(durationMs) {
                if (durationMs <= 0L) return@pointerInput
                val minGap = min(MIN_TRIM_MS, durationMs)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val w = size.width.toFloat()
                    /** Produces ms at for the video editor workflow. */
                    fun msAt(x: Float) = (x / w * durationMs).toLong().coerceIn(0L, durationMs)
                    val s0 = start
                    val e0 = end
                    val slop = 28.dp.toPx()
                    val dStart = abs(down.position.x - s0.toFloat() / durationMs * w)
                    val dEnd = abs(down.position.x - e0.toFloat() / durationMs * w)
                    // 0 = start handle, 1 = end handle, 2 = scrub
                    val target = when {
                        dStart <= slop && dStart <= dEnd -> 0
                        dEnd <= slop -> 1
                        else -> 2
                    }
                    down.consume()
                    if (target == 2) seek(msAt(down.position.x).coerceIn(s0, e0))
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        val deltaMs = ((ch.position.x - down.position.x) / w * durationMs).toLong()
                        when (target) {
                            0 -> trim((s0 + deltaMs).coerceIn(0L, end - minGap), end, true)
                            1 -> trim(start, (e0 + deltaMs).coerceIn(start + minGap, durationMs), false)
                            else -> seek(msAt(ch.position.x).coerceIn(start, end))
                        }
                        ch.consume()
                    }
                    gestureEnd()
                }
            }
        ) {
            if (durationMs <= 0L) return@Canvas
            val w = size.width
            val h = size.height
            val xs = startMs.toFloat() / durationMs * w
            val xe = endMs.toFloat() / durationMs * w
            val hw = 10.dp.toPx()
            val edge = 3.dp.toPx()
            val scrim = Color(0xB3000000)
            drawRect(scrim, Offset(0f, 0f), Size(xs, h))
            drawRect(scrim, Offset(xe, 0f), Size(w - xe, h))
            // Frame around the kept range, with a grip handle at each end.
            drawRect(accent, Offset(xs, 0f), Size(xe - xs, edge))
            drawRect(accent, Offset(xs, h - edge), Size(xe - xs, edge))
            drawRect(accent, Offset(xs, 0f), Size(hw, h))
            drawRect(accent, Offset(xe - hw, 0f), Size(hw, h))
            val grip = Color(0x99000000)
            drawLine(grip, Offset(xs + hw / 2, h * 0.35f), Offset(xs + hw / 2, h * 0.65f), 2.dp.toPx())
            drawLine(grip, Offset(xe - hw / 2, h * 0.35f), Offset(xe - hw / 2, h * 0.65f), 2.dp.toPx())
            // Playhead (read here, in the draw phase, so it only redraws this canvas)
            val p = position.longValue
            if (p in startMs..endMs) {
                val xp = p.toFloat() / durationMs * w
                drawLine(Color.White, Offset(xp, 0f), Offset(xp, h), 2.dp.toPx())
            }
        }
    }
}

/** Renders the speed panel UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun SpeedPanel(speed: Float, trimmedMs: Long, onSpeed: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        LazyRow(
            Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(SPEEDS) { s ->
                val sel = s == speed
                Text(
                    speedLabel(s),
                    color = if (sel) MaterialTheme.colorScheme.primary else Color(0xFFCCCCCC),
                    fontSize = 15.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .background(if (sel) Color(0x333B82F6) else Color(0xFF26262C))
                        .clickable { onSpeed(s) }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }
        }
        Text(
            stringResource(R.string.media_length_after_speed, formatTime((trimmedMs / speed).toLong())),
            color = Color(0xFF999999),
            fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
    }
}

/** Renders the audio panel UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun AudioPanel(
    hasAudio: Boolean,
    volume: Float,
    music: MusicTrack?,
    onVolume: (Float) -> Unit,
    onPickMusic: () -> Unit,
    onMusicVolume: (Float) -> Unit,
    onRemoveMusic: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        if (hasAudio) {
            VolumeRow(stringResource(R.string.media_video_sound), volume, onVolume)
        } else {
            Text(
                stringResource(R.string.media_video_no_sound),
                color = Color(0xFF888888),
                fontSize = 12.sp,
                modifier = Modifier.padding(vertical = 8.dp)
            )
        }
        if (music == null) {
            TextButton(onClick = onPickMusic) {
                Icon(Icons.Filled.MusicNote, null, tint = Color.White)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.media_add_background_music), color = Color.White)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.MusicNote, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(music.name, color = Color(0xFFDDDDDD), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButton(onClick = onPickMusic) { Text(stringResource(R.string.media_change)) }
                TextButton(onClick = onRemoveMusic) { Text(stringResource(R.string.media_remove)) }
            }
            VolumeRow(stringResource(R.string.media_music_volume), music.volume, onMusicVolume)
        }
    }
}

/** Renders the volume row UI from its current state and forwards user actions to the relevant callbacks. */
@Composable
private fun VolumeRow(label: String, value: Float, onValue: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color(0xFFDDDDDD), fontSize = 13.sp, modifier = Modifier.width(90.dp))
        Slider(value = value, onValueChange = onValue, valueRange = 0f..1f, modifier = Modifier.weight(1f))
        Text("${(value * 100).roundToInt()}%", color = Color(0xFF999999), fontSize = 12.sp, modifier = Modifier.width(40.dp))
    }
}
