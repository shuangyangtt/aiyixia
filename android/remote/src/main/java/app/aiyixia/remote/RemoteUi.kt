package app.aiyixia.remote

import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.aiyixia.Api
import app.aiyixia.Hls
import app.aiyixia.SPEEDS
import app.aiyixia.Watched
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object C {
    val bg = Color(0xFF15120F); val card = Color(0xFF2A2521); val bar = Color(0xFF221D19)
    val text = Color(0xFFF7F1EA); val dim = Color(0xFFB5ABA0); val orange = Color(0xFFFF7A1A); val gold = Color(0xFFF5C211)
}
internal fun speedLabel(v: Float) = if (v == 1f) "倍速" else (if (v == v.toInt().toFloat()) "${v.toInt()}" else "$v") + " 倍"

@Composable
internal fun T(s: String, modifier: Modifier = Modifier, size: TextUnit = 15.sp, color: Color = C.text, bold: Boolean = false, lines: Int = 1) =
    Text(s, modifier, color = color, fontSize = size, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, maxLines = lines,
        overflow = TextOverflow.Ellipsis, lineHeight = size * 1.4f)

/** 找片：分类 / 排序 / 搜索，往下滑自动加载。 */
private object Browse {
    val scope = MainScope()
    val items = mutableStateListOf<Api.Item>()
    var word by mutableStateOf("")
    var cat by mutableIntStateOf(0)
    var sort by mutableIntStateOf(1)
    var genre by mutableStateOf("")
    var region by mutableStateOf("")
    var year by mutableStateOf("")
    var total by mutableIntStateOf(0)
    var page by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var hot by mutableStateOf<List<String>>(emptyList())
    private var gen = 0

    init { reload(); scope.launch { hot = withContext(Dispatchers.IO) { Api.hot() } } }

    fun search(w: String) { word = w.trim(); reload() }
    fun reload() { gen++; items.clear(); page = 0; total = 0; error = null; loading = false; more() }
    fun more() {
        if (loading || (page > 0 && page * Api.PAGE >= total)) return
        loading = true
        val g = gen; val p = page + 1; val w = word; val c = Api.CATEGORIES[cat].second + (if (genre.isEmpty()) "" else ",$genre"); val r = region; val y = year; val s = Api.SORTS[sort].second
        scope.launch {
            try {
                val (l, n) = withContext(Dispatchers.IO) { if (w.isNotEmpty()) Api.search(w, p) else Api.browse(c, s, p, r, y) }
                if (g != gen) return@launch
                items.addAll(l.distinctBy { it.key }.filter { x -> items.none { it.key == x.key } }); total = n; page = p; error = null
            } catch (e: Exception) { if (g == gen) error = e.message ?: "加载失败" } finally { if (g == gen) loading = false }
        }
    }
}

@Composable
fun RemoteApp(p: Projector) {
    val ctx = LocalContext.current
    var detail by remember { mutableStateOf<Api.Item?>(null) }
    var settings by remember { mutableStateOf(false) }
    val verify by RemoteApplication.fetcher.needVerify.collectAsState()
    val scope = rememberCoroutineScope()
    val tab = RemoteApplication.tablet
    fun play(it: Api.Item, ep: String? = null) {
        if (!p.enabled) { tab.play(it, ep); return }
        if (!p.play(it, ep)) Toast.makeText(ctx, p.note.ifEmpty { "投影仪没连上" }, Toast.LENGTH_SHORT).show()
    }
    MaterialTheme(darkColorScheme(primary = C.orange, background = C.bg, surface = C.bg)) {
        Box(Modifier.fillMaxSize().background(C.bg)) {
            // 取剧集用的网页垫在最底下，平时完全盖住；网站要人机验证时露出来，由用户自己点
            AndroidView(factory = { c ->
                FrameLayout(c).apply {
                    fun attach() { removeAllViews(); val w = RemoteApplication.fetcher.web; (w.parent as? ViewGroup)?.removeView(w); addView(w) }
                    attach()
                    RemoteApplication.fetcher.onWebRecreated = { attach() }
                }
            }, modifier = Modifier.fillMaxSize())
            if (verify) {
                Row(Modifier.fillMaxWidth().background(C.bg).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    T("网站要求确认你不是机器人，请完成下面的验证", Modifier.weight(1f), size = 18.sp, bold = true)
                    Pill("先不看了", false) { RemoteApplication.fetcher.cancelAll() }
                }
            } else Column(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}) {
                Box(Modifier.weight(1f)) {
                    HomeView(p, onSettings = { settings = true }, onPlay = { play(it) }, onDetail = { detail = it })
                    detail?.let { d -> DetailView(p, d, onBack = { detail = null }, onPlay = { it, ep -> play(it, ep) }) }
                    if (settings) SettingsView(p) { settings = false }
                }
                if (p.enabled) NowBar(p, onEpisodes = { detail = it }) { item, ep, pos ->
                    // 转到平板：投影仪停下，平板从同一位置接着放
                    p.stop()
                    scope.launch { delay(400); p.use(false); tab.play(item, ep, pos) }
                }
            }
            if (!verify && tab.item != null) TabletPlayer(tab) {
                val item = tab.item!!; val ep = tab.ep?.key; val pos = tab.pos
                tab.stop()
                scope.launch {
                    val why = p.takeOver(item, ep, pos)
                    if (why != null) Toast.makeText(ctx, "没转过去：$why", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

// ───────────── 找片 ─────────────
@Composable
private fun HomeView(p: Projector, onSettings: () -> Unit, onPlay: (Api.Item) -> Unit, onDetail: (Api.Item) -> Unit) {
    val b = Browse
    val grid = rememberLazyGridState()
    val focus = LocalFocusManager.current
    var text by remember { mutableStateOf(b.word) }
    fun go(w: String) { text = w; b.search(w); focus.clearFocus() }
    BackHandler(b.word.isNotEmpty()) { go("") }
    LaunchedEffect(b.word) { grid.scrollToItem(0) }
    // 「继续观看」是后来才插到最上面的：人还停在顶部时，把它露出来
    LaunchedEffect(history(p).isEmpty()) { if (grid.firstVisibleItemIndex <= 1) grid.scrollToItem(0) }
    LaunchedEffect(grid) { snapshotFlow { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to b.items.size }.collect { (i, n) -> if (n > 0 && i >= n - 12) b.more() } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            T("爱壹夏点播台", size = 26.sp, color = C.orange, bold = true)
            Spacer(Modifier.width(14.dp))
            WhereSwitch(p)
            Spacer(Modifier.width(10.dp))
            if (p.enabled) LinkPill(p)
            Spacer(Modifier.weight(1f))
            BasicTextField(
                text, { text = it }, singleLine = true, textStyle = TextStyle(color = C.text, fontSize = 17.sp), cursorBrush = SolidColor(C.orange),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { go(text) }),
                modifier = Modifier.width(280.dp),
                decorationBox = { inner ->
                    Row(Modifier.clip(CircleShape).background(C.card).padding(start = 16.dp, end = 6.dp).height(46.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Search, null, tint = C.dim)
                        Box(Modifier.weight(1f).padding(horizontal = 10.dp)) { if (text.isEmpty()) T("搜片名、演员", size = 17.sp, color = C.dim); inner() }
                        if (text.isNotEmpty()) IconButton({ go("") }) { Icon(Icons.Default.Close, "清除", tint = C.dim) }
                    }
                },
            )
            IconButton(onSettings, Modifier.padding(start = 6.dp)) { Icon(Icons.Default.Settings, "设置", tint = C.dim) }
        }
        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), grid, contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (b.word.isEmpty() && history(p).isNotEmpty()) item(key = "history", span = { GridItemSpan(maxLineSpan) }) { HistoryRow(p, onPlay, onDetail) }
            item(key = "chips", span = { GridItemSpan(maxLineSpan) }) {
                if (b.word.isEmpty()) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    items(Api.CATEGORIES.size) { i -> Pill(Api.CATEGORIES[i].first, b.cat == i) { b.cat = i; b.genre = ""; b.reload() } }
                    item { Spacer(Modifier.width(14.dp)) }
                    items(Api.SORTS.size) { i -> Pill(Api.SORTS[i].first, b.sort == i) { b.sort = i; b.reload() } }
                    if (b.hot.isNotEmpty()) item { T("热搜", Modifier.padding(start = 14.dp), size = 14.sp, color = C.dim) }
                    items(b.hot) { w -> T(w, Modifier.clip(CircleShape).clickable { go(w) }.padding(10.dp, 9.dp), size = 15.sp, color = C.dim) }
                }
                    val genres = Api.GENRES[Api.CATEGORIES[b.cat].second] ?: emptyList()
                    if (genres.isNotEmpty()) FilterRow("类型", genres, b.genre) { b.genre = it; b.reload() }
                    FilterRow("地区", Api.REGIONS.map { it to it }, b.region) { b.region = it; b.reload() }
                    FilterRow("年份", Api.YEARS.map { it to it }, b.year) { b.year = it; b.reload() }
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    Pill("返回", false) { go("") }
                    T("「${b.word}」" + if (b.page > 0) "找到 ${b.total} 个" else "正在搜索…", Modifier.padding(start = 14.dp), color = C.dim)
                }
            }
            items(b.items, key = { it.key }) { x -> PosterCard(x, p, onPlay = { onPlay(x) }, onDetail = { onDetail(x) }) }
            if (b.loading || b.error != null) item(key = "state", span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(30.dp), contentAlignment = Alignment.Center) {
                    if (b.loading) CircularProgressIndicator() else Pill("加载失败，点这里重试", true) { b.more() }
                }
            }
        }
    }
}

@Composable
private fun FilterRow(name: String, options: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
    LazyRow(verticalAlignment = Alignment.CenterVertically) {
        item { T(name, Modifier.padding(end = 6.dp), size = 14.sp, color = C.dim) }
        items(listOf("全部" to "") + options) { (label, v) ->
            val on = v == value
            T(label, Modifier.clip(CircleShape).background(if (on) Color(0x33FF7A1A) else Color.Transparent).clickable { onPick(v) }.padding(13.dp, 7.dp),
                color = if (on) C.orange else C.text, bold = on)
        }
    }
}

/** 点海报：投影仪马上放。点下面的片名：看简介、选集。 */
@Composable
private fun PosterCard(x: Api.Item, p: Projector, onPlay: () -> Unit, onDetail: () -> Unit) {
    val on = p.status.key == x.key || p.pending?.key == x.key
    Column {
        Box(Modifier.fillMaxWidth().aspectRatio(0.7f).clip(RoundedCornerShape(12.dp)).background(C.card)
            .border(3.dp, if (on) C.orange else Color.Transparent, RoundedCornerShape(12.dp)).clickable(onClick = onPlay)) {
            AsyncImage(Api.coverUrl(x.cover, 360, 514), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (x.score.isNotEmpty()) T(x.score, Modifier.align(Alignment.TopEnd).padding(7.dp).background(C.gold, RoundedCornerShape(5.dp)).padding(horizontal = 6.dp), size = 13.sp, color = C.bg, bold = true)
            if (x.status.isNotEmpty()) T(x.status, Modifier.align(Alignment.BottomStart).padding(7.dp).background(Color(0xC0000000), RoundedCornerShape(5.dp)).padding(horizontal = 6.dp), size = 12.sp, color = Color.White)
            if (on && p.enabled) T("投影仪正在放", Modifier.align(Alignment.Center).background(C.orange, CircleShape).padding(12.dp, 5.dp), size = 14.sp, color = Color.White, bold = true)
        }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onDetail).padding(vertical = 8.dp, horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                T(x.title, bold = true)
                T(x.sub, size = 12.sp, color = C.dim)
            }
            T("选集 ›", Modifier.padding(start = 4.dp), size = 13.sp, color = C.orange)
        }
    }
}

@Composable
private fun HistoryRow(p: Projector, onPlay: (Api.Item) -> Unit, onDetail: (Api.Item) -> Unit) {
    var remove by remember { mutableStateOf<Api.Item?>(null) }
    Column {
        T("继续观看", Modifier.padding(vertical = 8.dp), size = 18.sp, bold = true)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(history(p), key = { it.item.key }) { w ->
                Row(Modifier.width(290.dp).height(96.dp).clip(RoundedCornerShape(12.dp)).background(C.card).clickable { onPlay(w.item) }) {
                    AsyncImage(Api.coverUrl(w.item.cover), null, Modifier.width(67.dp).fillMaxHeight(), contentScale = ContentScale.Crop)
                    Column(Modifier.weight(1f).padding(start = 12.dp, top = 10.dp, bottom = 8.dp)) {
                        T(w.item.title, bold = true)
                        T(listOf(w.epName, if (w.pos > 0) "看到 ${Hls.fmt(w.pos / 1000.0)}" else "").filter { it.isNotEmpty() }.joinToString("　"), size = 13.sp, color = C.dim)
                        Spacer(Modifier.weight(1f))
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color(0x33FFFFFF))) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(if (w.dur > 0) (w.pos.toFloat() / w.dur).coerceIn(0f, 1f) else 0f).background(C.orange))
                        }
                    }
                    Column {
                        IconButton({ remove = w.item }, Modifier.size(42.dp)) { Icon(Icons.Default.Close, "从记录里去掉", Modifier.size(17.dp), tint = C.dim) }
                        IconButton({ onDetail(w.item) }, Modifier.size(42.dp)) { Icon(Icons.Default.FormatListNumbered, "选集", Modifier.size(20.dp), tint = C.orange) }
                    }
                }
            }
        }
    }
    remove?.let { x ->
        AlertDialog({ remove = null }, title = { Text("从「继续观看」里去掉？") }, text = { Text(x.title) },
            confirmButton = { TextButton({ if (p.enabled) p.forget(x.key) else { RemoteApplication.store.forget(x.key); RemoteApplication.tablet.historyTick++ }; remove = null }) { Text("去掉") } }, dismissButton = { TextButton({ remove = null }) { Text("留着") } })
    }
}

@Composable
internal fun Pill(s: String, on: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) =
    T(s, modifier.clip(CircleShape).background(if (on) C.orange else C.card).clickable(onClick = onClick).padding(16.dp, 9.dp), size = 15.sp, color = if (on) Color.White else C.text, bold = on)

/** 观看记录：投影仪和平板各记各的。 */
private fun history(p: Projector): List<Watched> {
    if (p.enabled) return p.history
    RemoteApplication.tablet.historyTick          // 读一下它，记录变了界面才会刷新
    return RemoteApplication.store.history
}

/** 在哪里放：投影仪，还是这台平板。 */
@Composable
private fun WhereSwitch(p: Projector) {
    Row(Modifier.clip(CircleShape).background(C.card).padding(3.dp)) {
        for ((on, label, icon) in listOf(Triple(true, "投影仪", Icons.Default.Videocam), Triple(false, "平板", Icons.Default.TabletAndroid))) {
            val sel = p.enabled == on
            Row(Modifier.clip(CircleShape).background(if (sel) C.orange else Color.Transparent).clickable { p.use(on) }.padding(14.dp, 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(18.dp), tint = if (sel) Color.White else C.dim)
                T(label, Modifier.padding(start = 6.dp), color = if (sel) Color.White else C.dim, bold = sel)
            }
        }
    }
}

@Composable
private fun LinkPill(p: Projector) {
    val (color, s) = when (p.link) {
        Link.Ok -> Color(0xFF2EC27E) to "投影仪已连上"
        Link.Off -> Color(0xFFE5484D) to p.note.ifEmpty { "投影仪没连上" } + "，点这里重连"
        else -> C.gold to p.note.ifEmpty { "正在连投影仪…" }
    }
    Row(Modifier.clip(CircleShape).background(C.card).clickable(p.link == Link.Off) { p.connect() }.padding(14.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        T(s, Modifier.padding(start = 8.dp).widthIn(max = 250.dp), size = 14.sp, color = C.dim)
    }
}

// ───────────── 简介、选集 ─────────────
@Composable
private fun DetailView(p: Projector, base: Api.Item, onBack: () -> Unit, onPlay: (Api.Item, String?) -> Unit) {
    BackHandler(onBack = onBack)
    var item by remember(base.key) { mutableStateOf(base) }
    var loading by remember(base.key) { mutableStateOf(true) }
    var error by remember(base.key) { mutableStateOf<String?>(null) }
    var tries by remember(base.key) { mutableIntStateOf(0) }
    LaunchedEffect(base.key, tries) {
        loading = true; error = null
        RemoteApplication.fetcher.cancelAll()
        try {
            val r = RemoteApplication.fetcher.resolve(base.key, null, detail = true, urgentReq = true)
            item = Api.withDetail(base, r.detail, r.playlist)
        } catch (e: Exception) { error = e.message ?: "没取到" }
        loading = false
    }
    val w = history(p).firstOrNull { it.item.key == base.key }
    val tabletOn = RemoteApplication.tablet.item != null
    // 剧集还没取完就点了播放：取剧集会被播放打断，看完回来再取一次
    LaunchedEffect(tabletOn) { if (!tabletOn && error != null && item.episodes.isEmpty()) tries++ }
    val nowEp = if (p.status.key == base.key) p.status.epKey else w?.epKey
    Row(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}.padding(start = 24.dp, end = 24.dp, top = 16.dp)) {
        Column(Modifier.width(230.dp)) {
            Pill("‹ 返回", false, onClick = onBack)
            AsyncImage(Api.coverUrl(item.cover, 460, 656), null, Modifier.padding(top = 12.dp).fillMaxWidth().aspectRatio(0.7f).clip(RoundedCornerShape(14.dp)).background(C.card), contentScale = ContentScale.Crop)
        }
        Spacer(Modifier.width(26.dp))
        LazyVerticalGrid(GridCells.Adaptive(if (item.episodes.any { it.label.length > 5 }) 170.dp else 92.dp), Modifier.weight(1f), contentPadding = PaddingValues(bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    T(item.title, size = 28.sp, bold = true, lines = 2)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (item.score.isNotEmpty()) T("${item.score} 分", Modifier.padding(end = 12.dp), size = 16.sp, color = C.gold, bold = true)
                        T(listOf(item.year, item.region, item.kind, item.genre, item.lang, item.status).filter { it.isNotEmpty() }.distinct().joinToString(" · "), color = C.dim)
                    }
                    if (item.director.isNotEmpty()) T("导演：${item.director}", color = C.dim)
                    if (item.stars.isNotEmpty()) T("主演：${item.stars}", color = C.dim, lines = 2)
                    if (item.desc.isNotEmpty()) T(item.desc, color = C.dim, lines = 6)
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Pill(if (w != null && (w.pos > 0 || w.epName.isNotEmpty())) "▶ 在${if (p.enabled) "投影仪" else "平板"}上接着看 ${w.epName}" else "▶ 在${if (p.enabled) "投影仪" else "平板"}上播放", true) { onPlay(item, null) }
                        if (loading) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); T("正在取剧集…", color = C.dim) }
                        if (error != null) Pill("剧集没取到，点这里重试", false) { tries++ }
                    }
                    if (item.serial) T("共 ${item.episodes.size} 集", Modifier.padding(top = 6.dp), color = C.dim)
                }
            }
            if (item.serial) items(item.episodes, key = { it.key }) { e ->
                val on = e.key == nowEp
                Box(Modifier.clip(RoundedCornerShape(10.dp)).background(if (on) C.orange else C.card).clickable { onPlay(item, e.key) }.padding(8.dp, 12.dp), contentAlignment = Alignment.Center) {
                    T(e.label, color = if (on) Color.White else C.text, bold = on)
                }
            }
        }
    }
}

// ───────────── 底部遥控条 ─────────────
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NowBar(p: Projector, onEpisodes: (Api.Item) -> Unit, toTablet: (Api.Item, String?, Long) -> Unit) {
    val s = p.status
    val wait = p.pending
    if (s.key.isEmpty() && wait == null) return
    val item = wait ?: p.history.firstOrNull { it.item.key == s.key }?.item ?: Api.Item(s.key, s.title, s.cover)
    val ready = wait == null && p.link == Link.Ok
    var drag by remember { mutableStateOf<Float?>(null) }
    var speeds by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(C.bar).padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val d = s.dur.coerceAtLeast(1)
            val at = drag ?: s.pos.toFloat()
            T(Hls.fmt(if (ready) at / 1000.0 else 0.0), Modifier.widthIn(min = 58.dp), size = 14.sp, color = if (drag != null) C.orange else C.dim)
            ThinSlider(at.coerceIn(0f, d.toFloat()), d.toFloat(), ready && s.dur > 0, Modifier.weight(1f), { drag = it }) { drag?.let { p.seek(it.toLong()) }; drag = null }
            T(Hls.fmt(s.dur / 1000.0), Modifier.padding(start = 10.dp), size = 14.sp, color = C.dim)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                AsyncImage(Api.coverUrl(item.cover), null, Modifier.height(64.dp).width(45.dp).clip(RoundedCornerShape(7.dp)).background(C.card), contentScale = ContentScale.Crop)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    T(item.title + if (wait == null && s.epName.isNotEmpty()) "　${s.epName}" else "", size = 16.sp, bold = true)
                    T(when {
                        wait != null -> "正在投影仪上打开…"
                        s.verify -> "网站在投影仪上要求人机验证，请到投影仪上完成"
                        s.error.isNotEmpty() -> "没放出来：${s.error}"
                        s.loading -> "正在加载…"
                        !s.playing -> "已暂停"
                        else -> "投影仪正在放"
                    }, size = 13.sp, color = if (s.error.isNotEmpty() && wait == null) Color(0xFFFF8A80) else C.dim)
                }
            }
            Ctl(Icons.Default.SkipPrevious, "上一集", ready && s.index > 0) { p.prev() }
            Ctl(Icons.Default.Replay10, "退 10 秒", ready) { p.seekBy(-10_000) }
            Box(Modifier.padding(horizontal = 8.dp).size(62.dp).clip(CircleShape).background(C.orange).clickable(ready) { if (s.error.isNotEmpty()) p.retry() else p.playPause() }, contentAlignment = Alignment.Center) {
                Icon(if (s.error.isNotEmpty()) Icons.Default.Refresh else if (s.playing) Icons.Default.Pause else Icons.Default.PlayArrow, "暂停 / 继续", Modifier.size(36.dp), tint = Color.White)
            }
            Ctl(Icons.Default.Forward10, "进 10 秒", ready) { p.seekBy(10_000) }
            Ctl(Icons.Default.SkipNext, "下一集", ready && s.index + 1 < s.count) { p.next() }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (ready && s.error.isEmpty()) IconButton({ toTablet(item, s.epKey.ifEmpty { null }, s.pos) }) { Icon(Icons.Default.TabletAndroid, "转到平板看", tint = C.text) }
                if (s.count > 1) Pill("选集", false) { onEpisodes(item) }
                Box(Modifier.padding(horizontal = 8.dp)) {
                    Pill(speedLabel(s.speed), s.speed != 1f) { speeds = true }
                    DropdownMenu(speeds, { speeds = false }) {
                        for (v in SPEEDS) DropdownMenuItem({ Text(if (v == 1f) "正常速度" else speedLabel(v), color = if (v == s.speed) C.orange else C.text) }, { p.speed(v); speeds = false })
                    }
                }
                Icon(Icons.AutoMirrored.Filled.VolumeUp, "音量", tint = C.dim)
                ThinSlider(s.vol.toFloat(), s.maxVol.toFloat(), p.link == Link.Ok, Modifier.width(110.dp).padding(start = 8.dp), { p.volume(it.toInt()) }) {}
                Ctl(Icons.Default.Close, "停止", p.link == Link.Ok) { p.stop() }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThinSlider(v: Float, max: Float, on: Boolean, modifier: Modifier, change: (Float) -> Unit, done: () -> Unit) {
    val colors = SliderDefaults.colors(thumbColor = C.orange, activeTrackColor = C.orange, inactiveTrackColor = Color(0x33FFFFFF))
    Slider(v, change, modifier.height(34.dp), on, valueRange = 0f..max.coerceAtLeast(1f), onValueChangeFinished = done, colors = colors,
        thumb = { Box(Modifier.size(20.dp).clip(CircleShape).background(if (on) C.orange else C.dim)) },
        track = { s ->
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Color(0x33FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth((s.value / max.coerceAtLeast(1f)).coerceIn(0f, 1f)).background(C.orange))
            }
        })
}

@Composable
internal fun Ctl(icon: ImageVector, label: String, on: Boolean, onClick: () -> Unit) =
    IconButton(onClick, Modifier.size(54.dp), on) { Icon(icon, label, Modifier.size(32.dp), tint = if (on) C.text else Color(0x44FFFFFF)) }

// ───────────── 设置 ─────────────
@Composable
private fun SettingsView(p: Projector, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    var host by remember(p.host) { mutableStateOf(p.host) }
    Column(Modifier.fillMaxSize().background(C.bg).clickable(enabled = false) {}.verticalScroll(rememberScrollState()).padding(24.dp, 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Pill("‹ 返回", false, onClick = onBack)
        T("投影仪", size = 24.sp, color = C.orange, bold = true)
        LinkPill(p)
        T("投影仪要开着、和平板连同一个 WiFi，并且打开了网络调试。投影仪上没有爱壹夏时，会自动装上。", color = C.dim, lines = 3)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(host, { host = it }, label = { Text("投影仪地址") }, singleLine = true)
            Pill("保存并连接", true) { p.saveHost(host) }
        }
        T("平板播放", Modifier.padding(top = 10.dp), size = 24.sp, color = C.orange, bold = true)
        val st = RemoteApplication.store
        var ads by remember { mutableStateOf(st.skipAds) }
        var auto by remember { mutableStateOf(st.autoNext) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Pill("去掉广告：${if (ads) "开" else "关"}", ads) { ads = !ads; st.skipAds = ads }
            Pill("自动放下一集：${if (auto) "开" else "关"}", auto) { auto = !auto; st.autoNext = auto }
        }
        T("版本 ${BuildConfig.VERSION_NAME}", color = C.dim)
    }
}
