package app.talewind

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.Tracks
import kotlinx.coroutines.delay

/** How wide the picture is for its height; null without one. */
fun Tracks.videoAspect(): Float? {
    val track = groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected } ?: return null
    val f = (0 until track.length).firstOrNull(track::isTrackSelected)?.let(track::getTrackFormat) ?: return null
    if (f.width <= 0 || f.height <= 0) return null
    val aspect = f.width * f.pixelWidthHeightRatio / f.height
    // Phones record upright video lying down.
    return if (f.rotationDegrees % 180 == 0) aspect else 1 / aspect
}

/** The moving picture. While it isn't on screen, nothing is decoded and the book just sounds. */
@Composable
private fun Picture(vm: PlayerViewModel, ui: PlayerUi, aspect: Float, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { context ->
            SurfaceView(context).also {
                it.contentDescription = "Video"
                vm.showVideoOn(it)
            }
        },
        modifier = modifier.aspectRatio(aspect),
        update = { it.keepScreenOn = ui.isPlaying },
        onRelease = vm::stopVideoOn,
    )
}

/** In place of the cover. */
@Composable
fun VideoArtwork(vm: PlayerViewModel, ui: PlayerUi, aspect: Float) {
    Box(contentAlignment = Alignment.BottomEnd) {
        Picture(vm, ui, aspect)
        FilledTonalIconButton(onClick = { vm.fullScreen.value = true }, modifier = Modifier.padding(8.dp)) { Icon(Icons.Default.Fullscreen, "Full screen") }
    }
}

@Composable
fun FullScreenVideo(vm: PlayerViewModel, ui: PlayerUi, prefs: Prefs, aspect: Float) {
    val close = { vm.fullScreen.value = false }
    BackHandler(onBack = close)
    val activity = LocalContext.current as? ComponentActivity
    DisposableEffect(activity, aspect > 1) {
        val window = activity?.window ?: return@DisposableEffect onDispose {}
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        activity.requestedOrientation = if (aspect > 1) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onDispose {
            bars.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    var controls by remember { mutableStateOf(true) }
    var touched by remember { mutableIntStateOf(0) }
    val accessibility = LocalAccessibilityManager.current
    // Also when headphones or the sleep timer paused it.
    LaunchedEffect(ui.isPlaying) { if (!ui.isPlaying) controls = true }
    LaunchedEffect(controls, touched, ui.isPlaying) {
        if (!controls || !ui.isPlaying) return@LaunchedEffect
        // Longer, or for good, for people who need more time to reach them.
        delay(accessibility?.calculateRecommendedTimeoutMillis(4_000, containsIcons = true, containsText = true, containsControls = true) ?: 4_000)
        controls = false
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = if (controls) "Hide controls" else "Show controls") { controls = !controls },
        contentAlignment = Alignment.Center,
    ) {
        Picture(vm, ui, aspect)
        // White on the picture, whatever the app's theme.
        if (controls) MaterialTheme(colorScheme = darkColorScheme()) {
            Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White) {
                Column(Modifier.safeDrawingPadding().padding(horizontal = 24.dp)) {
                    Timeline(vm, ui, prefs, onMove = { touched++ })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        SkipButton(false, { touched++; vm.skipBack() }, big = true)
                        IconButton(onClick = { touched++; vm.togglePlay() }, modifier = Modifier.size(56.dp)) { PlayPauseIcon(ui, 40.dp) }
                        SkipButton(true, { touched++; vm.skipForward() }, big = true)
                        IconButton(onClick = close, modifier = Modifier.size(56.dp)) { Icon(Icons.Default.FullscreenExit, "Leave full screen", Modifier.size(32.dp)) }
                    }
                }
            }
        }
    }
}

/** All there is in the small window over other apps. */
@Composable
fun SmallWindow(vm: PlayerViewModel, ui: PlayerUi) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val aspect = ui.videoAspect
        if (aspect != null) Picture(vm, ui, aspect) else ui.book?.let { Cover(it, Modifier.aspectRatio(1f)) }
    }
}

/** Whether Talewind is in its small window now. Closing that window pauses the book. */
@Composable
fun inSmallWindow(vm: PlayerViewModel): Boolean {
    val activity = LocalContext.current as? ComponentActivity ?: return false
    var small by remember { mutableStateOf(activity.isInPictureInPictureMode) }
    DisposableEffect(activity) {
        val listener = Consumer<PictureInPictureModeChangedInfo> {
            small = it.isInPictureInPictureMode
            // Going back to the full app starts it first; closing the window doesn't.
            if (!small && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) vm.pause()
        }
        activity.addOnPictureInPictureModeChangedListener(listener)
        onDispose { activity.removeOnPictureInPictureModeChangedListener(listener) }
    }
    return small
}

/** Moves a playing video to a small window when the person leaves Talewind, while this is on screen. */
@Composable
fun SmallWindowOnLeaving(wanted: Boolean, aspect: Float) {
    val activity = LocalContext.current as? ComponentActivity ?: return
    if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
    DisposableEffect(activity, wanted, aspect) {
        fun params(enter: Boolean) = PictureInPictureParams.Builder()
            // Android refuses windows that are narrower or wider.
            .setAspectRatio(Rational((aspect.coerceIn(0.42f, 2.38f) * 1000).toInt(), 1000))
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAutoEnterEnabled(enter) }
            .build()
        val leaving = Runnable { if (wanted) runCatching { activity.enterPictureInPictureMode(params(true)) } }
        // The person can forbid small windows in Android's settings, and then these fail.
        runCatching { activity.setPictureInPictureParams(params(wanted)) }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) activity.addOnUserLeaveHintListener(leaving)
        onDispose {
            activity.removeOnUserLeaveHintListener(leaving)
            // In the small window itself this has to stay as it is.
            if (!activity.isInPictureInPictureMode) runCatching { activity.setPictureInPictureParams(params(false)) }
        }
    }
}
