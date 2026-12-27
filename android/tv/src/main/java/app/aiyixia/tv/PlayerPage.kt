package app.aiyixia.tv

import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import app.aiyixia.Hls
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import app.aiyixia.Playback
import app.aiyixia.SPEEDS

enum class Panel { None, Episodes, Speed }

/**
 * 播放页的遥控键：确认 = 暂停 / 继续，左右 = 快退 / 快进（按住越走越快），上 = 选集，下 / 菜单 = 倍速，返回 = 退出。
 */
class PlayerKeys(private val core: Playback) {
    private val scope = MainScope()
    var panel by mutableStateOf(Panel.None)
    var barUntil by mutableLongStateOf(0)
    /** 正在快进 / 快退到哪里（松手半秒后才真的跳过去） */
    var target by mutableStateOf<Long?>(null)
    private var seekId = 0

    fun showBar(ms: Long = 4000) { barUntil = System.currentTimeMillis() + ms }

    private fun step(dir: Int, repeat: Int) {
        if (core.dur <= 0) return
        val by = when { repeat < 5 -> 10_000L; repeat < 20 -> 20_000L; else -> 60_000L }
        target = ((target ?: core.pos) + dir * by).coerceIn(0, core.dur - 1000)
        showBar()
        val id = ++seekId
        scope.launch {
            delay(500)
            if (id != seekId) return@launch
            target?.let { core.seekTo(it) }
            target = null
        }
    }

    /** 返回 true = 这个键处理掉了。 */
    fun onKey(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val code = e.keyCode
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { if (down && e.repeatCount == 0) { core.toggle(); showBar() }; return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (down) core.setPlay(true); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (down) { core.setPlay(false); showBar() }; return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { if (down) core.stop(); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) core.next(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) core.prev(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) step(1, e.repeatCount); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) step(-1, e.repeatCount); return true }
            KeyEvent.KEYCODE_BACK -> { if (!down) { if (panel != Panel.None) panel = Panel.None else core.stop() }; return true }
            KeyEvent.KEYCODE_MENU -> { if (down && e.repeatCount == 0) panel = if (panel == Panel.Speed) Panel.None else Panel.Speed; return true }
        }
        if (panel != Panel.None) return false             // 面板开着：方向键和确认键交给面板
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (down && e.repeatCount == 0) { core.toggle(); showBar() }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) step(-1, e.repeatCount)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) step(1, e.repeatCount)
            KeyEvent.KEYCODE_DPAD_UP -> if (down) panel = if (core.item?.serial == true) Panel.Episodes else Panel.Speed
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) panel = Panel.Speed
            else -> return false
        }
        return true
    }
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerPage(core: Playback, keys: PlayerKeys) {
    val item = core.item ?: return
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { keys.panel = Panel.None; keys.showBar(6000); while (true) { now = System.currentTimeMillis(); delay(300) } }
    LaunchedEffect(core.epIndex, item.key) { keys.showBar(6000) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { c ->
                PlayerView(c).apply { useController = false; isFocusable = false; setShutterBackgroundColor(android.graphics.Color.BLACK) }
            },
            update = { it.player = core.player }, onRelease = { it.player = null }, modifier = Modifier.fillMaxSize(),
        )
        when {
            core.error != null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                T("没放出来", size = 28.sp, bold = true)
                T(core.error!!, Modifier.padding(top = 10.dp), size = 18.sp, color = C.dim, lines = 3)
                T("按确认键重试，按返回键退出", Modifier.padding(top = 16.dp), size = 18.sp, color = C.orange)
            }
            core.loading -> T("正在打开 ${item.title} ${core.epLabel}…", Modifier.align(Alignment.Center), size = 24.sp)
            core.buffering && keys.target == null -> T("缓冲中…", Modifier.align(Alignment.Center).background(Color(0x99000000), RoundedCornerShape(10.dp)).padding(18.dp, 8.dp), size = 20.sp)
        }
        val bar = keys.panel == Panel.None && (now < keys.barUntil || !core.playing || keys.target != null)
        if (bar && core.error == null) Bar(core, keys, Modifier.align(Alignment.BottomCenter))
        if (keys.panel != Panel.None) PanelView(core, keys, Modifier.align(Alignment.BottomCenter))
        core.notice?.let { T(it, Modifier.align(Alignment.TopCenter).padding(top = 30.dp).background(Color(0xB3000000), RoundedCornerShape(10.dp)).padding(18.dp, 8.dp), size = 20.sp) }
    }
}

@Composable
private fun Bar(core: Playback, keys: PlayerKeys, modifier: Modifier) {
    val pos = keys.target ?: core.pos
    Column(modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000)))).padding(start = 48.dp, end = 48.dp, top = 60.dp, bottom = 26.dp)) {
        T("${core.item?.title ?: ""}  ${core.epLabel}", size = 26.sp, bold = true)
        Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            T(if (core.playing) "▶" else "❚❚", Modifier.width(38.dp), size = 20.sp, color = C.orange)
            T(Hls.fmt(pos / 1000.0), size = 19.sp, bold = keys.target != null)
            Box(Modifier.weight(1f).padding(horizontal = 16.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x44FFFFFF))) {
                val d = core.dur.coerceAtLeast(1).toFloat()
                Box(Modifier.fillMaxHeight().fillMaxWidth((core.buffered / d).coerceIn(0f, 1f)).background(Color(0x55FFFFFF)))
                Box(Modifier.fillMaxHeight().fillMaxWidth((pos / d).coerceIn(0f, 1f)).background(C.orange))
            }
            T(Hls.fmt(core.dur / 1000.0), size = 19.sp)
        }
        val hint = "确认 暂停　左右 快进快退　" + (if (core.item?.serial == true) "上 选集　" else "") + "下 倍速" + (if (core.speed != 1f) "（现在 ${speedLabel(core.speed)}）" else "")
        T(hint, Modifier.padding(top = 10.dp), size = 15.sp, color = C.dim)
    }
}

fun speedLabel(v: Float) = (if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()) + " 倍"

@Composable
private fun PanelView(core: Playback, keys: PlayerKeys, modifier: Modifier) {
    val item = core.item ?: return
    val focus = remember(keys.panel) { FocusRequester() }
    LaunchedEffect(keys.panel) { repeat(10) { if (focus.tryFocus()) return@LaunchedEffect; delay(60) } }
    Column(modifier.fillMaxWidth().background(Color(0xF015120F)).padding(horizontal = 48.dp, vertical = 20.dp)) {
        if (keys.panel == Panel.Speed) {
            T("倍速", Modifier.padding(bottom = 12.dp), size = 20.sp, color = C.dim)
            Row(Modifier.focusGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val at = SPEEDS.indexOf(core.speed).coerceAtLeast(0)
                SPEEDS.forEachIndexed { i, v ->
                    Btn(if (v == 1f) "正常" else speedLabel(v), if (i == at) Modifier.focusRequester(focus) else Modifier, on = v == core.speed) {
                        core.changeSpeed(v); keys.panel = Panel.None; keys.showBar()
                    }
                }
            }
        } else {
            T("${item.title}　共 ${item.episodes.size} 集", Modifier.padding(bottom = 6.dp), size = 20.sp, color = C.dim)
            Episodes(item, core.epIndex, Modifier.fillMaxWidth().height(230.dp), focus) { keys.panel = Panel.None; if (it != core.epIndex) core.playEpisode(it) }
        }
    }
}
