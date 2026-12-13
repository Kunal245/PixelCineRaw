package com.kunal.pixelcineraw.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kunal.pixelcineraw.camera.CinemaViewModel
import com.kunal.pixelcineraw.camera.ColorProfile
import com.kunal.pixelcineraw.camera.RecordedClip
import com.kunal.pixelcineraw.ui.theme.*
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

private val TabularPlaybackStyle = TextStyle(fontFeatureSettings = TABULAR_NUMS)

private fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

/**
 * In-app Cinema Clip Gallery & Video Playback Viewer with 1-Tap `IG SDR` Exporter.
 *
 * Allows browsing any recorded clip in Movies/PixelCineRaw, playing it with hardware
 * MediaPlayer, inspecting HDR10+ / HLG10 / Rec.709 color profile telemetry, and converting
 * any HDR10+ / HLG10 clip into an Instagram-safe 8-bit Rec.709 SDR MP4 (<Name>_IG_SDR.mp4)
 * without touching the original 1000-nit master.
 */
@Composable
fun PlaybackScreen(
    viewModel: CinemaViewModel,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cameraState by viewModel.state.collectAsStateWithLifecycle()
    val clips by viewModel.galleryClips.collectAsStateWithLifecycle()
    val selectedUri by viewModel.selectedClipUri.collectAsStateWithLifecycle()
    val isExporting by viewModel.isExportingIgSdr.collectAsStateWithLifecycle()
    val exportProgress by viewModel.exportProgress.collectAsStateWithLifecycle()
    val exportingClipName by viewModel.exportingClipName.collectAsStateWithLifecycle()
    val exportedShareEvent by viewModel.exportedShareEvent.collectAsStateWithLifecycle()
    val exportError by viewModel.exportError.collectAsStateWithLifecycle()

    val selectedClip = remember(clips, selectedUri) {
        clips.firstOrNull { it.uri == selectedUri } ?: clips.firstOrNull()
    }

    var surfaceRef by remember { mutableStateOf<Surface?>(null) }
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var isPrepared by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var currentPosMs by remember { mutableIntStateOf(0) }
    var durationMs by remember { mutableIntStateOf(1) }
    var isScrubbing by remember { mutableStateOf(false) }
    var videoDisplayW by remember { mutableIntStateOf(16) }
    var videoDisplayH by remember { mutableIntStateOf(9) }

    val stripListState = rememberLazyListState()
    val headClipUri = clips.firstOrNull()?.uri
    var previousHeadUri by remember { mutableStateOf<android.net.Uri?>(null) }
    LaunchedEffect(headClipUri) {
        if (headClipUri != null && previousHeadUri != null && headClipUri != previousHeadUri) {
            stripListState.animateScrollToItem(0)
        }
        previousHeadUri = headClipUri
    }

    LaunchedEffect(Unit) {
        viewModel.loadGalleryClips()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.loadGalleryClips()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    BackHandler {
        if (isExporting) {
            viewModel.cancelIgSdrExport()
        } else {
            onClose()
        }
    }

    // Match window HDR display mode to the clip currently being previewed
    DisposableEffect(selectedClip?.uri, selectedClip?.colorTransfer) {
        val activity = context.findActivity()
        if (activity != null && selectedClip != null) {
            val clipIsHdr = selectedClip.isHdr10Plus || selectedClip.isHlg10
            activity.window.colorMode = if (clipIsHdr) {
                ActivityInfo.COLOR_MODE_HDR
            } else {
                ActivityInfo.COLOR_MODE_DEFAULT
            }
        }
        onDispose {
            val camIsHdr = cameraState.colorProfile == ColorProfile.HLG_10BIT ||
                cameraState.colorProfile == ColorProfile.HDR10_PLUS
            activity?.window?.colorMode = if (camIsHdr) {
                ActivityInfo.COLOR_MODE_HDR
            } else {
                ActivityInfo.COLOR_MODE_DEFAULT
            }
        }
    }

    // Handle IG SDR export completion -> Toast + Share Sheet (ACTION_SEND)
    LaunchedEffect(exportedShareEvent) {
        val event = exportedShareEvent ?: return@LaunchedEffect
        Toast.makeText(
            context,
            "Saved ${event.displayName} (Rec.709 SDR)",
            Toast.LENGTH_LONG
        ).show()

        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, event.outputUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(shareIntent, "Share IG SDR Video")
            )
        } catch (e: Exception) {
            Log.w("PlaybackScreen", "Failed to open share chooser", e)
        }
        viewModel.consumeExportShareEvent()
    }

    LaunchedEffect(exportError) {
        val err = exportError ?: return@LaunchedEffect
        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
        viewModel.consumeExportError()
    }

    // Prepare MediaPlayer whenever selected clip or TextureView surface changes
    DisposableEffect(selectedClip?.uri, surfaceRef) {
        val clip = selectedClip
        val surf = surfaceRef
        var mp: MediaPlayer? = null

        isPrepared = false
        isPlaying = false
        currentPosMs = 0

        if (clip != null && surf != null && surf.isValid) {
            val fallbackW = if (clip.rotation == 90 || clip.rotation == 270) clip.height else clip.width
            val fallbackH = if (clip.rotation == 90 || clip.rotation == 270) clip.width else clip.height
            if (fallbackW > 0 && fallbackH > 0) {
                videoDisplayW = fallbackW
                videoDisplayH = fallbackH
            }
            durationMs = clip.durationMs.toInt().coerceAtLeast(1)

            try {
                mp = MediaPlayer().apply {
                    setDataSource(context, clip.uri)
                    setSurface(surf)
                    isLooping = true
                    setOnVideoSizeChangedListener { _, w, h ->
                        if (w > 0 && h > 0) {
                            videoDisplayW = w
                            videoDisplayH = h
                        }
                    }
                    setOnPreparedListener { preparedMp ->
                        durationMs = preparedMp.duration.coerceAtLeast(1)
                        isPrepared = true
                        preparedMp.start()
                        isPlaying = true
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.w("PlaybackScreen", "MediaPlayer error what=$what extra=$extra")
                        true
                    }
                    prepareAsync()
                }
                mediaPlayerRef = mp
            } catch (e: Exception) {
                Log.e("PlaybackScreen", "Failed to prepare MediaPlayer for ${clip.uri}", e)
            }
        }

        onDispose {
            mediaPlayerRef = null
            isPrepared = false
            isPlaying = false
            try {
                mp?.stop()
            } catch (_: Exception) {}
            try {
                mp?.release()
            } catch (_: Exception) {}
        }
    }

    // Smooth seekbar timecode polling
    LaunchedEffect(isPlaying, isPrepared, isScrubbing) {
        while (isPlaying && isPrepared && !isScrubbing) {
            try {
                val pos = mediaPlayerRef?.currentPosition
                if (pos != null && pos >= 0) {
                    currentPosMs = pos
                }
            } catch (_: Exception) {}
            delay(100L)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(CinemaObsidian)
    ) {
        // 1. Center Video Surface Area
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 64.dp, bottom = 184.dp),
            contentAlignment = Alignment.Center
        ) {
            if (selectedClip == null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.VideoLibrary,
                        contentDescription = null,
                        tint = CinemaGray,
                        modifier = Modifier.size(44.dp)
                    )
                    Text(
                        text = "NO RECORDED CLIPS YET",
                        color = CinemaWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "Clips saved in Movies/PixelCineRaw appear here",
                        color = CinemaGray,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            } else {
                val targetAspect = (videoDisplayW.toFloat() / videoDisplayH.toFloat().coerceAtLeast(1f))
                    .coerceIn(0.3f, 3.0f)
                val containerAspect = constraints.maxWidth.toFloat().coerceAtLeast(1f) /
                    constraints.maxHeight.toFloat().coerceAtLeast(1f)
                val matchHeightFirst = containerAspect > targetAspect

                Box(
                    modifier = Modifier
                        .aspectRatio(targetAspect, matchHeightConstraintsFirst = matchHeightFirst)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black)
                        .clickable(enabled = isPrepared) {
                            val mp = mediaPlayerRef ?: return@clickable
                            if (mp.isPlaying) {
                                mp.pause()
                                isPlaying = false
                            } else {
                                mp.start()
                                isPlaying = true
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                        surfaceRef?.release()
                                        surfaceRef = Surface(st)
                                    }

                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        surfaceRef?.release()
                                        surfaceRef = null
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                }
                            }
                        }
                    )

                    if (!isPlaying && isPrepared) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .background(CinemaCapsuleBg)
                                .border(0.75.dp, CinemaSpecularTop, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = "Play",
                                tint = CinemaWhite,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                }
            }
        }

        // 2. Top Playback Header (Back, File & Color Telemetry, Direct Share)
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .displayCutoutPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            GlassCircleActionButton(
                isActive = false,
                activeColor = CinemaAmber,
                size = 42.dp,
                onClick = {
                    if (isExporting) viewModel.cancelIgSdrExport()
                    onClose()
                }
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to Camera",
                    tint = CinemaWhite,
                    modifier = Modifier.size(20.dp)
                )
            }

            if (selectedClip != null) {
                val badgeColor = when {
                    selectedClip.isHdr10Plus -> CinemaHdrPink
                    selectedClip.isHlg10 -> CinemaGold
                    selectedClip.isIgSdr -> CinemaGreen
                    else -> CinemaCyan
                }
                val dispW = if (selectedClip.rotation == 90 || selectedClip.rotation == 270) selectedClip.height else selectedClip.width
                val dispH = if (selectedClip.rotation == 90 || selectedClip.rotation == 270) selectedClip.width else selectedClip.height
                val sizeMb = selectedClip.sizeBytes / (1024f * 1024f)

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 10.dp)
                        .drawBehind {
                            val r = CornerRadius(18.dp.toPx())
                            drawRoundRect(color = CinemaCapsuleBg, cornerRadius = r)
                            drawRoundRect(
                                brush = Brush.verticalGradient(listOf(CinemaSpecularTop, CinemaSpecularBottom)),
                                cornerRadius = r,
                                style = Stroke(0.5.dp.toPx())
                            )
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = selectedClip.displayName,
                        color = CinemaWhite,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = selectedClip.colorBadge,
                            color = badgeColor,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace
                        )
                        if (dispW > 0 && dispH > 0) {
                            Text(
                                text = "${dispW}×${dispH}",
                                color = CinemaGray,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                style = TabularPlaybackStyle
                            )
                        }
                        if (selectedClip.fps > 0) {
                            Text(
                                text = "${selectedClip.fps}p",
                                color = CinemaGray,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                style = TabularPlaybackStyle
                            )
                        }
                        Text(
                            text = String.format(Locale.US, "%.1fMB", sizeMb),
                            color = CinemaGray,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            style = TabularPlaybackStyle
                        )
                    }
                }

                GlassCircleActionButton(
                    isActive = false,
                    activeColor = CinemaAmber,
                    size = 42.dp,
                    onClick = {
                        try {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "video/mp4"
                                putExtra(Intent.EXTRA_STREAM, selectedClip.uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, "Share Clip"))
                        } catch (e: Exception) {
                            Log.w("PlaybackScreen", "Failed to share clip", e)
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = "Share Clip",
                        tint = CinemaWhite,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                Spacer(modifier = Modifier.size(42.dp))
            }
        }

        // 3. Bottom Transport, 1-Tap `IG SDR` Exporter Pill & Clip Strip
        if (selectedClip != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .displayCutoutPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .drawBehind {
                        val r = CornerRadius(22.dp.toPx())
                        drawRoundRect(color = CinemaGlassSheetBg, cornerRadius = r)
                        drawRoundRect(
                            brush = Brush.verticalGradient(listOf(CinemaSpecularTop, CinemaSpecularBottom)),
                            cornerRadius = r,
                            style = Stroke(0.5.dp.toPx())
                        )
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Seekbar + Play/Pause + IG SDR 1-Tap Export Pill
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GlassCircleActionButton(
                        isActive = isPlaying,
                        activeColor = CinemaAmber,
                        enabled = isPrepared,
                        size = 38.dp,
                        onClick = {
                            val mp = mediaPlayerRef ?: return@GlassCircleActionButton
                            if (mp.isPlaying) {
                                mp.pause()
                                isPlaying = false
                            } else {
                                mp.start()
                                isPlaying = true
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = CinemaWhite,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Slider(
                            value = currentPosMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                            onValueChange = { pos ->
                                isScrubbing = true
                                currentPosMs = pos.roundToInt()
                            },
                            onValueChangeFinished = {
                                try {
                                    mediaPlayerRef?.seekTo(currentPosMs)
                                } catch (_: Exception) {}
                                isScrubbing = false
                            },
                            valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
                            enabled = isPrepared,
                            colors = SliderDefaults.colors(
                                thumbColor = CinemaAmber,
                                activeTrackColor = CinemaAmber,
                                inactiveTrackColor = CinemaBorderInactive
                            ),
                            modifier = Modifier.height(26.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = formatDurationMs(currentPosMs.toLong()),
                                color = CinemaWhite,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                style = TabularPlaybackStyle
                            )
                            Text(
                                text = formatDurationMs(durationMs.toLong()),
                                color = CinemaGray,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                style = TabularPlaybackStyle
                            )
                        }
                    }

                    // Prominent 1-Tap `IG SDR` Export Button
                    IgSdrActionPill(
                        clip = selectedClip,
                        isExporting = isExporting,
                        exportProgress = exportProgress,
                        onExportClick = {
                            try {
                                mediaPlayerRef?.pause()
                                isPlaying = false
                            } catch (_: Exception) {}
                            viewModel.exportClipToIgSdr(selectedClip)
                        },
                        onCancelClick = {
                            viewModel.cancelIgSdrExport()
                        }
                    )
                }

                if (isExporting) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "TONE-MAPPING ${exportingClipName ?: ""} -> REC.709 SDR",
                                color = CinemaAmber,
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${(exportProgress * 100f).roundToInt()}%",
                                color = CinemaWhite,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                style = TabularPlaybackStyle
                            )
                        }
                        LinearProgressIndicator(
                            progress = { exportProgress.coerceIn(0f, 1f) },
                            color = CinemaAmber,
                            trackColor = CinemaBorderInactive,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(CircleShape)
                        )
                    }
                }

                // Horizontal Gallery Clip Strip
                if (clips.isNotEmpty()) {
                    LazyRow(
                        state = stripListState,
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(clips, key = { it.uri.toString() }) { clip ->
                            val isSelected = clip.uri == selectedClip.uri
                            ClipStripThumbnail(
                                clip = clip,
                                isSelected = isSelected,
                                onClick = { viewModel.selectGalleryClip(clip.uri) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IgSdrActionPill(
    clip: RecordedClip,
    isExporting: Boolean,
    exportProgress: Float,
    onExportClick: () -> Unit,
    onCancelClick: () -> Unit
) {
    val pct = (exportProgress * 100f).roundToInt().coerceIn(0, 100)
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .drawBehind {
                val r = CornerRadius(size.height / 2f, size.height / 2f)
                drawRoundRect(
                    color = if (isExporting) CinemaAmber.copy(alpha = 0.24f) else CinemaAmber,
                    cornerRadius = r
                )
                drawRoundRect(
                    color = CinemaAmber,
                    cornerRadius = r,
                    style = Stroke(0.75.dp.toPx())
                )
            }
            .clickable {
                if (isExporting) onCancelClick() else onExportClick()
            }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (isExporting) {
            CircularProgressIndicator(
                progress = { exportProgress.coerceIn(0f, 1f) },
                color = CinemaAmber,
                trackColor = CinemaBorderInactive,
                strokeWidth = 2.dp,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = "IG SDR $pct%",
                color = CinemaWhite,
                fontSize = 10.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
                style = TabularPlaybackStyle
            )
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Cancel IG SDR Export",
                tint = CinemaWhite,
                modifier = Modifier.size(13.dp)
            )
        } else {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = "Export Instagram Safe SDR",
                tint = CinemaObsidian,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = if (clip.isIgSdr) "RE-SDR" else "IG SDR",
                color = CinemaObsidian,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.04.sp
            )
        }
    }
}

@Composable
private fun ClipStripThumbnail(
    clip: RecordedClip,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val borderColor = if (isSelected) CinemaAmber else CinemaBorderInactive
    val badgeText = when {
        clip.isIgSdr -> "IG"
        clip.isHdr10Plus -> "HDR10+"
        clip.isHlg10 -> "HLG"
        else -> "SDR"
    }
    val badgeColor = when {
        clip.isIgSdr -> CinemaGreen
        clip.isHdr10Plus -> CinemaHdrPink
        clip.isHlg10 -> CinemaGold
        else -> CinemaCyan
    }

    Box(
        modifier = Modifier
            .size(width = 74.dp, height = 50.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(CinemaElevated)
            .border(if (isSelected) 1.5.dp else 0.6.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        if (clip.thumbnail != null) {
            Image(
                bitmap = clip.thumbnail.asImageBitmap(),
                contentDescription = clip.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Default.Movie,
                contentDescription = clip.displayName,
                tint = CinemaGray,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(20.dp)
            )
        }

        // Top-left color space pill
        Text(
            text = badgeText,
            color = badgeColor,
            fontSize = 7.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(3.dp)
                .background(Color(0xB8090A0C), RoundedCornerShape(4.dp))
                .padding(horizontal = 4.dp, vertical = 1.dp)
        )

        // Bottom-right duration
        Text(
            text = formatDurationMs(clip.durationMs),
            color = CinemaWhite,
            fontSize = 7.5.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            style = TabularPlaybackStyle,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(3.dp)
                .background(Color(0xB8090A0C), RoundedCornerShape(4.dp))
                .padding(horizontal = 4.dp, vertical = 1.dp)
        )
    }
}
