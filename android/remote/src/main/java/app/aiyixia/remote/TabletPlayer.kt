package app.aiyixia.remote

import android.app.Activity
import android.graphics.Color as AColor
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import app.aiyixia.Hls
import app.aiyixia.Playback
import app.aiyixia.SPEEDS
import kotlinx.coroutines.delay
import kotlin.math.abs

private enum class Drag { None, Seek, Light, Volume }

/**
 * 平板上的全屏播放页。点一下出 / 收按钮，双击左右退 / 进 10 秒、双击中间暂停；
 * 左右滑拖进度，左半边上下滑调亮度，右半边上下滑调音量。
 */
@OptIn(UnstableApi::class)
@Composable
fun TabletPlayer(core: Playback, toProjector: () -> Unit) {
    val item = core.item ?: return
    val window = (LocalContext.current as Activity).window
    var bars by remember { mutableStateOf(true) }
    var touched by remember { mutableIntStateOf(0) }           // 每次操作 +1，重新计时收起
    var episodes by remember { mutableStateOf(false) }
    var speeds by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<Long?>(null) }     // 正在拖到哪里
    var hint by remember { mutableStateOf<String?>(null) }
    BackHandler { if (episodes) episodes = false else core.stop() }
    DisposableEffect(Unit) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        }
    }
    LaunchedEffect(touched, core.playing, bars, speeds, target) {
        if (bars && core.playing && !speeds && target == null) { delay(4000); bars = false }
    }
    LaunchedEffect(hint) { if (hint != null) { delay(900); hint = null } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { c -> PlayerView(c).apply { useController = false; setShutterBackgroundColor(AColor.BLACK) } },
            update = { it.player = core.player }, onRelease = { it.player = null }, modifier = Modifier.fillMaxSize(),
        )
        // 手势层
        Box(Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { bars = !bars; touched++ },
                    onDoubleTap = { o ->
                        when {
                            o.x < size.width / 3 -> { core.seekTo(core.pos - 10_000); hint = "退 10 秒" }
                            o.x > size.width * 2 / 3 -> { core.seekTo(core.pos + 10_000); hint = "进 10 秒" }
                            else -> core.toggle()
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // 屏幕边缘的滑动留给系统（返回、通知栏）
                    val edge = 40.dp.toPx()
                    if (down.position.x < edge || down.position.x > size.width - edge || down.position.y < edge || down.position.y > size.height - edge) return@awaitEachGesture
                    var mode = Drag.None
                    val pos0 = core.pos
                    val vol0 = core.volume
                    val light0 = window.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        val dx = c.position.x - down.position.x
                        val dy = c.position.y - down.position.y
                        if (mode == Drag.None && maxOf(abs(dx), abs(dy)) > viewConfiguration.touchSlop * 1.5f) {
                            mode = if (abs(dx) > abs(dy)) Drag.Seek else if (down.position.x < size.width / 2) Drag.Light else Drag.Volume
                        }
                        if (mode != Drag.None && c.positionChange() != androidx.compose.ui.geometry.Offset.Zero) c.consume()
                        when (mode) {
                            // 划满整个屏幕宽 = 3 分钟
                            Drag.Seek -> if (core.dur > 0) { target = (pos0 + (dx / size.width * 180_000).toLong()).coerceIn(0, core.dur - 1000); bars = true }
                            Drag.Light -> {
                                val v = (light0 - dy / size.height * 1.3f).coerceIn(0.01f, 1f)
                                window.attributes = window.attributes.apply { screenBrightness = v }
                                hint = "亮度 ${(v * 100).toInt()}%"
                            }
                            Drag.Volume -> {
                                val v = (vol0 - dy / size.height * 1.3f * core.maxVolume).toInt().coerceIn(0, core.maxVolume)
                                if (v != core.volume) core.volume = v
                                hint = "音量 ${v * 100 / core.maxVolume}%"
                            }
                            Drag.None -> {}
                        }
                    }
                    if (mode == Drag.Seek) { target?.let { core.seekTo(it) }; target = null; touched++ }
                }
            })
        // 中间的提示
        val tip = target?.let { "${Hls.fmt(it / 1000.0)} / ${Hls.fmt(core.dur / 1000.0)}" } ?: hint ?: core.notice
        when {
            core.error != null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                T("没放出来", size = 24.sp, bold = true)
                T(core.error!!, Modifier.padding(vertical = 12.dp), color = C.dim, lines = 3)
                Pill("重试", true) { core.retry() }
            }
            tip != null -> T(tip, Modifier.align(Alignment.Center).background(Color(0xB3000000), RoundedCornerShape(12.dp)).padding(22.dp, 12.dp), size = 22.sp, bold = true)
            core.loading || core.buffering -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                if (core.loading) T("正在打开…", Modifier.padding(top = 12.dp), color = C.dim)
            }
        }
        if (bars || core.error != null) {
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent))).padding(start = 10.dp, end = 20.dp, top = 10.dp, bottom = 30.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Ctl(Icons.AutoMirrored.Filled.ArrowBack, "返回", true) { core.stop() }
                T(item.title + if (core.epLabel.isNotEmpty()) "　${core.epLabel}" else "", Modifier.weight(1f).padding(horizontal = 8.dp), size = 20.sp, bold = true)
                Row(Modifier.clip(CircleShape).background(Color(0x55FFFFFF)).clickable { toProjector() }.padding(16.dp, 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Videocam, null, Modifier.size(19.dp), tint = Color.White)
                    T("转到投影仪", Modifier.padding(start = 7.dp), bold = true)
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE0000000)))).padding(start = 26.dp, end = 26.dp, top = 40.dp, bottom = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val d = core.dur.coerceAtLeast(1).toFloat()
                    T(Hls.fmt((target ?: core.pos) / 1000.0), Modifier.widthIn(min = 62.dp), size = 15.sp)
                    ThinSlider((target ?: core.pos).toFloat().coerceIn(0f, d), d, core.dur > 0 && !core.loading, Modifier.weight(1f), { target = it.toLong() }) { target?.let { core.seekTo(it) }; target = null; touched++ }
                    T(Hls.fmt(core.dur / 1000.0), Modifier.padding(start = 12.dp), size = 15.sp)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    Ctl(Icons.Default.SkipPrevious, "上一集", core.hasPrev) { touched++; core.prev() }
                    Ctl(Icons.Default.Replay10, "退 10 秒", core.dur > 0) { touched++; core.seekTo(core.pos - 10_000) }
                    Box(Modifier.padding(horizontal = 10.dp).size(62.dp).clip(CircleShape).background(C.orange).clickable { touched++; core.toggle() }, contentAlignment = Alignment.Center) {
                        Icon(if (core.playing) Icons.Default.Pause else Icons.Default.PlayArrow, "暂停 / 继续", Modifier.size(36.dp), tint = Color.White)
                    }
                    Ctl(Icons.Default.Forward10, "进 10 秒", core.dur > 0) { touched++; core.seekTo(core.pos + 10_000) }
                    Ctl(Icons.Default.SkipNext, "下一集", core.hasNext) { touched++; core.next() }
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                        if (item.serial) Pill("选集", false) { episodes = true }
                        Box(Modifier.padding(start = 10.dp)) {
                            Pill(speedLabel(core.speed), core.speed != 1f) { speeds = true }
                            DropdownMenu(speeds, { speeds = false }) {
                                for (v in SPEEDS) DropdownMenuItem({ Text(if (v == 1f) "正常速度" else speedLabel(v), color = if (v == core.speed) C.orange else C.text) }, { core.changeSpeed(v); speeds = false })
                            }
                        }
                    }
                }
            }
        }
        // 选集：从右边出来，点空白处收起
        if (episodes) Box(Modifier.fillMaxSize().clickable(null, null) { episodes = false }) {
            Column(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(400.dp).background(C.bar).clickable(null, null) {}.padding(start = 20.dp, end = 20.dp, top = 20.dp)) {
                T("共 ${item.episodes.size} 集", Modifier.padding(bottom = 12.dp), size = 18.sp, bold = true)
                LazyVerticalGrid(GridCells.Adaptive(if (item.episodes.any { it.label.length > 5 }) 160.dp else 82.dp), state = rememberLazyGridState(core.epIndex), contentPadding = PaddingValues(bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    itemsIndexed(item.episodes, key = { _, e -> e.key }) { i, e ->
                        val on = i == core.epIndex
                        Box(Modifier.clip(RoundedCornerShape(10.dp)).background(if (on) C.orange else C.card).clickable { episodes = false; if (!on) core.playEpisode(i) }.padding(6.dp, 12.dp), contentAlignment = Alignment.Center) {
                            T(e.label, color = if (on) Color.White else C.text, bold = on)
                        }
                    }
                }
            }
        }
    }
}
