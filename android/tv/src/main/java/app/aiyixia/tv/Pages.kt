package app.aiyixia.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.aiyixia.Api
import app.aiyixia.Hls
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.aiyixia.Playback

/** 一行片子（分类 + 排序），往右翻到头时自动取下一页。 */
class Shelf(val title: String, private val cid: String, private val sort: Int) {
    val items = mutableStateListOf<Api.Item>()
    val list = LazyListState()
    var error by mutableStateOf<String?>(null)
    private var page = 0
    private var total = 1
    private var loading = false

    suspend fun more() {
        if (loading || page * Api.PAGE >= total) return
        loading = true
        try {
            val (l, n) = withContext(Dispatchers.IO) { Api.browse(cid, sort, page + 1) }
            page++; total = n; error = null
            items.addAll(l.filter { x -> items.none { it.key == x.key } })
        } catch (e: Exception) { error = e.message ?: "加载失败" } finally { loading = false }
    }
}

/** 首页的状态留在这里：看完片回来，还停在原来那张海报上。 */
object HomeState {
    val scope = MainScope()
    val shelves = listOf(
        Shelf("热门电影", "0,1,3", 2), Shelf("热门电视剧", "0,1,4", 2), Shelf("最近更新", "0,1", 0),
        Shelf("热门综艺", "0,1,5", 2), Shelf("热门动漫", "0,1,6", 2), Shelf("高分电影", "0,1,3", 3),
    )
    val list = LazyListState()
    var last = ""
    fun load() = scope.launch { for (s in shelves) if (s.items.isEmpty()) s.more() }
}

fun FocusRequester.tryFocus() = runCatching { requestFocus() }.isSuccess

@Composable
fun HomePage(core: Playback) {
    val history = remember(core.historyTick) { TvApp.store.history }
    val first = remember { FocusRequester() }
    val back = remember { FocusRequester() }
    val restore = remember { HomeState.last }
    LaunchedEffect(Unit) {
        HomeState.load()
        // 等海报出来再选中，遥控器一按就能用
        repeat(60) {
            if (restore.isNotEmpty() && back.tryFocus()) return@LaunchedEffect
            if (restore.isEmpty() && (history.isNotEmpty() || HomeState.shelves[0].items.isNotEmpty()) && first.tryFocus()) return@LaunchedEffect
            delay(150)
        }
        first.tryFocus()
    }
    LazyColumn(Modifier.fillMaxSize(), HomeState.list, contentPadding = PaddingValues(top = 22.dp, bottom = 30.dp)) {
        item(key = "top") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 40.dp).focusGroup(), verticalAlignment = Alignment.CenterVertically) {
                T("爱壹夏", size = 30.sp, color = C.orange, bold = true)
                Spacer(Modifier.width(26.dp))
                for (i in 1 until Api.CATEGORIES.size) {
                    Btn(Api.CATEGORIES[i].first, if (i == 1) Modifier.focusProperties { left = FocusRequester.Cancel } else Modifier) { BrowseState.open(i); Nav.screen = Screen.Browse }
                    Spacer(Modifier.width(12.dp))
                }
                Spacer(Modifier.weight(1f))
                Btn("搜索") { Nav.screen = Screen.Search }
                Spacer(Modifier.width(12.dp))
                Btn("设置", Modifier.focusProperties { right = FocusRequester.Cancel }) { Nav.screen = Screen.Settings }
            }
        }
        if (history.isNotEmpty()) item(key = "history") {
            ShelfTitle("继续观看")
            LazyRow(Modifier.focusGroup(), contentPadding = PaddingValues(horizontal = 40.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                itemsIndexed(history, key = { _, w -> w.item.key }) { i, w ->
                    val id = "h|${w.item.key}"
                    Poster(
                        w.item, Modifier.mark(id, restore, back).then(if (i == 0) Modifier.focusRequester(first) else Modifier),
                        sub = listOf(w.epName, if (w.pos > 0) Hls.fmt(w.pos / 1000.0) else "").filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null },
                        progress = if (w.dur > 0) w.pos.toFloat() / w.dur else null, onFocus = { HomeState.last = id },
                    ) { core.play(w.item) }
                }
            }
        }
        itemsIndexed(HomeState.shelves, key = { _, s -> s.title }) { n, s ->
            ShelfTitle(s.title)
            if (s.items.isEmpty()) Box(Modifier.fillMaxWidth().height(238.dp).padding(horizontal = 40.dp), contentAlignment = Alignment.CenterStart) {
                if (s.error != null) Btn("加载失败，按确认重试") { HomeState.scope.launch { s.more() } } else T("正在加载…", color = C.dim)
            } else LazyRow(Modifier.focusGroup(), s.list, contentPadding = PaddingValues(horizontal = 40.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                itemsIndexed(s.items, key = { _, x -> x.key }) { i, x ->
                    if (i >= s.items.size - 8) LaunchedEffect(s.items.size) { HomeState.scope.launch { s.more() } }
                    val id = "${s.title}|${x.key}"
                    Poster(x, Modifier.mark(id, restore, back).then(if (n == 0 && i == 0 && history.isEmpty()) Modifier.focusRequester(first) else Modifier),
                        onFocus = { HomeState.last = id }) { Nav.screen = Screen.Detail(x) }
                }
            }
        }
    }
}

private fun Modifier.mark(id: String, want: String, r: FocusRequester) = if (id == want) focusRequester(r) else this

@Composable
private fun ShelfTitle(s: String) = T(s, Modifier.padding(start = 42.dp, top = 14.dp), size = 21.sp, bold = true)

// ───────────── 详情 ─────────────
@Composable
fun DetailPage(core: Playback, base: Api.Item, from: Screen) {
    BackHandler { Nav.screen = from }
    var item by remember(base.key) { mutableStateOf(base) }
    var loading by remember(base.key) { mutableStateOf(true) }
    var error by remember(base.key) { mutableStateOf<String?>(null) }
    var tries by remember(base.key) { mutableIntStateOf(0) }
    val watched = remember(core.historyTick, base.key) { TvApp.store.watched(base.key) }
    val play = remember { FocusRequester() }
    LaunchedEffect(base.key, tries) {
        play.tryFocus()
        if (item.episodes.isNotEmpty()) { loading = false; return@LaunchedEffect }
        loading = true; error = null
        try {
            val r = TvApp.fetcher.resolve(base.key, null, detail = true, urgentReq = true)
            item = Api.withDetail(base, r.detail, r.playlist)
        } catch (e: Exception) { error = e.message }
        loading = false
    }
    Row(Modifier.fillMaxSize().padding(start = 40.dp, end = 30.dp, top = 30.dp)) {
        Column(Modifier.width(230.dp)) {
            AsyncImage(Api.coverUrl(item.cover, 460, 656), null, Modifier.fillMaxWidth().aspectRatio(0.7f).clip(RoundedCornerShape(14.dp)).background(C.card), contentScale = ContentScale.Crop)
        }
        Spacer(Modifier.width(30.dp))
        Column(Modifier.weight(1f)) {
            T(item.title, size = 32.sp, bold = true)
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (item.score.isNotEmpty()) T("${item.score} 分", Modifier.padding(end = 14.dp), size = 18.sp, color = C.gold, bold = true)
                T(listOf(item.year, item.region, item.kind, item.genre, item.lang, item.status).filter { it.isNotEmpty() }.distinct().joinToString(" · "), size = 17.sp, color = C.dim)
            }
            if (item.stars.isNotEmpty()) T("主演：${item.stars}", Modifier.padding(top = 6.dp), size = 16.sp, color = C.dim)
            if (item.desc.isNotEmpty()) T(item.desc, Modifier.padding(top = 8.dp), size = 16.sp, color = C.dim, lines = 3, lineHeight = 23.sp)
            Row(Modifier.padding(top = 16.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                val label = when {
                    watched != null && (watched.pos > 0 || watched.epName.isNotEmpty()) -> "▶  接着看 ${watched.epName} ${if (watched.pos > 0) Hls.fmt(watched.pos / 1000.0) else ""}".trimEnd()
                    else -> "▶  播放"
                }
                Btn(label, Modifier.focusRequester(play)) { core.play(item) }
                if (error != null) Btn("剧集没取到，重试") { tries++ }
                if (loading) T("正在取剧集…", size = 16.sp, color = C.dim)
            }
            if (item.serial) {
                T("共 ${item.episodes.size} 集", Modifier.padding(top = 14.dp, bottom = 4.dp), size = 17.sp, color = C.dim)
                Episodes(item, item.episodes.indexOfFirst { it.key == watched?.epKey }, Modifier.fillMaxWidth().weight(1f)) { core.play(item, item.episodes[it].key) }
            }
        }
    }
}

/** 选集格子。current 是正在看的那一集（橙色边），打开时滚到它。 */
@Composable
fun Episodes(item: Api.Item, current: Int, modifier: Modifier, focus: FocusRequester? = null, onPick: (Int) -> Unit) {
    val at = current.coerceAtLeast(0)
    val grid = rememberLazyGridState(at)
    val wide = remember(item.key, item.episodes.size) { item.episodes.any { it.label.length > 5 } }
    LazyVerticalGrid(
        GridCells.Adaptive(if (wide) 190.dp else 104.dp), modifier.focusGroup(), grid,
        contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        itemsIndexed(item.episodes, key = { _, e -> e.key }) { i, e ->
            Btn(e.label, Modifier.fillMaxWidth().then(if (i == at && focus != null) Modifier.focusRequester(focus) else Modifier), on = i == current) { onPick(i) }
        }
    }
}

// ───────────── 分类 ─────────────
/** 分类页的状态：从详情或播放回来时，筛选条件和选中的海报都还在。 */
object BrowseState {
    var cat by mutableIntStateOf(1)
    var genre by mutableStateOf("")
    var region by mutableStateOf("")
    var year by mutableStateOf("")
    var sort by mutableIntStateOf(1)
    val items = mutableStateListOf<Api.Item>()
    var note by mutableStateOf("")
    var failed by mutableStateOf(false)
    var grid by mutableStateOf(LazyGridState())
    var last = ""
    private var page = 0
    private var total = 1
    private var gen = 0
    private var loading = false
    val cid get() = Api.CATEGORIES[cat].second

    fun open(c: Int) { cat = c; genre = ""; region = ""; year = ""; sort = 1; grid = LazyGridState(); reload() }
    fun reload() { gen++; items.clear(); page = 0; total = 1; loading = false; last = ""; more() }
    fun more() {
        if (loading || page * Api.PAGE >= total) return
        loading = true; failed = false
        if (page == 0) note = "正在加载…"
        val g = gen
        val c = if (genre.isEmpty()) cid else "$cid,$genre"
        HomeState.scope.launch {
            try {
                val (l, n) = withContext(Dispatchers.IO) { Api.browse(c, Api.SORTS[sort].second, page + 1, region, year) }
                if (g != gen) return@launch
                page++; total = n
                items.addAll(l.distinctBy { it.key }.filter { x -> items.none { it.key == x.key } })
                note = if (items.isEmpty()) "没有符合条件的片，换个条件试试" else "共 $n 部"
            } catch (e: Exception) { if (g == gen) { failed = true; note = "加载失败" } } finally { if (g == gen) loading = false }
        }
    }
}

@Composable
fun BrowsePage(core: Playback) {
    BackHandler { Nav.screen = Screen.Home }
    val s = BrowseState
    val first = remember { FocusRequester() }
    val back = remember { FocusRequester() }
    val restore = remember { s.last }
    LaunchedEffect(Unit) { repeat(20) { if ((if (restore.isNotEmpty()) back else first).tryFocus()) return@LaunchedEffect; delay(80) }; first.tryFocus() }
    val full: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
    LazyVerticalGrid(
        GridCells.Adaptive(136.dp), Modifier.fillMaxSize(), s.grid, contentPadding = PaddingValues(start = 40.dp, end = 40.dp, top = 20.dp, bottom = 30.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item("genre", full) {
            val all = listOf("全部" to "") + (Api.GENRES[s.cid] ?: emptyList())
            Chips(Api.CATEGORIES[s.cat].first, all.map { it.first }, all.indexOfFirst { it.second == s.genre }, first) { s.genre = all[it].second; s.reload() }
        }
        item("region", full) {
            Chips("地区", listOf("全部") + Api.REGIONS, Api.REGIONS.indexOf(s.region) + 1) { s.region = if (it == 0) "" else Api.REGIONS[it - 1]; s.reload() }
        }
        item("year", full) {
            val ys = Api.YEARS
            Chips("年份", listOf("全部") + ys, ys.indexOf(s.year) + 1) { s.year = if (it == 0) "" else ys[it - 1]; s.reload() }
        }
        item("sort", full) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Chips("排序", Api.SORTS.map { it.first }, s.sort) { s.sort = it; s.reload() } }
                if (s.failed) Btn("加载失败，重试") { s.more() } else T(s.note, size = 16.sp, color = C.dim)
            }
        }
        itemsIndexed(s.items, key = { _, x -> x.key }) { i, x ->
            if (i >= s.items.size - 12) LaunchedEffect(s.items.size) { s.more() }
            Poster(x, Modifier.padding(top = 8.dp).mark(x.key, restore, back), onFocus = { s.last = x.key }) { Nav.screen = Screen.Detail(x, Screen.Browse) }
        }
    }
}

/** 一排筛选条件：左边是名称，右边左右选，按确认生效。 */
@Composable
private fun Chips(name: String, options: List<String>, at: Int, focus: FocusRequester? = null, onPick: (Int) -> Unit) {
    val sel = at.coerceAtLeast(0)
    val list = rememberLazyListState((sel - 3).coerceAtLeast(0))
    Row(verticalAlignment = Alignment.CenterVertically) {
        T(name, Modifier.width(74.dp), size = 18.sp, color = C.dim)
        LazyRow(Modifier.focusGroup(), list, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(options) { i, o -> Btn(o, if (i == sel && focus != null) Modifier.focusRequester(focus) else Modifier, on = i == sel) { onPick(i) } }
        }
    }
}

// ───────────── 搜索 ─────────────
object SearchState {
    var text by mutableStateOf("")
    var word by mutableStateOf("")
    val items = mutableStateListOf<Api.Item>()
    var hot by mutableStateOf<List<String>>(emptyList())
    var note by mutableStateOf("")
    private var gen = 0
    fun go(kw: String) {
        val k = kw.trim()
        if (k.isEmpty()) return
        text = k; word = k; items.clear(); note = "正在搜索…"
        val g = ++gen
        HomeState.scope.launch {
            try {
                val (l, n) = withContext(Dispatchers.IO) { Api.search(k, 1) }
                if (g != gen) return@launch
                items.addAll(l.distinctBy { it.key }); note = if (l.isEmpty()) "没有找到「$k」" else "「$k」找到 $n 个"
            } catch (e: Exception) { if (g == gen) note = "搜索失败：${e.message}" }
        }
    }
}

@Composable
fun SearchPage(core: Playback) {
    BackHandler { Nav.screen = Screen.Home }
    val s = SearchState
    val field = remember { FocusRequester() }
    val result = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (s.items.isEmpty()) field.tryFocus() else { delay(200); result.tryFocus() }
        if (s.hot.isEmpty()) s.hot = withContext(Dispatchers.IO) { Api.hot() }
    }
    LaunchedEffect(s.items.size) { if (s.items.isNotEmpty()) { delay(200); result.tryFocus() } }
    Column(Modifier.fillMaxSize().padding(top = 28.dp)) {
        Row(Modifier.padding(horizontal = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                s.text, { s.text = it }, singleLine = true,
                textStyle = TextStyle(color = C.text, fontSize = 22.sp), cursorBrush = SolidColor(C.orange),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { s.go(s.text) }),
                modifier = Modifier.width(440.dp).focusRequester(field).onFocusChanged { focused = it.isFocused },
                decorationBox = { inner ->
                    Box(Modifier.clip(RoundedCornerShape(12.dp)).background(C.card).border(3.dp, if (focused) C.orange else Color.Transparent, RoundedCornerShape(12.dp)).padding(16.dp, 12.dp)) {
                        if (s.text.isEmpty()) T("片名、演员", size = 22.sp, color = C.dim)
                        inner()
                    }
                },
            )
            Spacer(Modifier.width(14.dp))
            Btn("搜索") { s.go(s.text) }
            Spacer(Modifier.width(18.dp))
            T(s.note, size = 17.sp, color = C.dim)
        }
        if (s.hot.isNotEmpty()) LazyRow(Modifier.padding(top = 14.dp).focusGroup(), contentPadding = PaddingValues(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(s.hot) { _, w -> Btn(w) { s.go(w) } }
        }
        LazyVerticalGrid(
            GridCells.Adaptive(136.dp), Modifier.fillMaxSize().padding(top = 8.dp).focusGroup(), contentPadding = PaddingValues(40.dp, 14.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            itemsIndexed(s.items, key = { _, x -> x.key }) { i, x ->
                Poster(x, if (i == 0) Modifier.focusRequester(result) else Modifier) { Nav.screen = Screen.Detail(x, Screen.Search) }
            }
        }
    }
}

// ───────────── 设置 ─────────────
@Composable
fun SettingsPage(core: Playback) {
    BackHandler { Nav.screen = Screen.Home }
    val first = remember { FocusRequester() }
    var ads by remember { mutableStateOf(TvApp.store.skipAds) }
    var auto by remember { mutableStateOf(TvApp.store.autoNext) }
    LaunchedEffect(Unit) { first.tryFocus() }
    Column(Modifier.fillMaxSize().padding(40.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        T("设置", size = 30.sp, color = C.orange, bold = true)
        Btn("去掉广告：${if (ads) "开" else "关"}", Modifier.focusRequester(first)) { ads = !ads; TvApp.store.skipAds = ads }
        Btn("自动放下一集：${if (auto) "开" else "关"}") { auto = !auto; TvApp.store.autoNext = auto }
        T("去广告改了以后，从下一次开始播放起生效", size = 16.sp, color = C.dim)
        T("版本 ${BuildConfig.VERSION_NAME}", size = 16.sp, color = C.dim)
    }
}
