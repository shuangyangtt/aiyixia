package app.aiyixia

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import coil3.compose.AsyncImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val Orange = Color(0xFFE66100)

class MainActivity : ComponentActivity() {
    private val tab = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Orange, secondary = Color(0xFF1C71D8))) {
                Root(tab)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        App.downloads.pump()      // 在后台时没能启动前台服务的任务，回来后接着下
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        if (i.hasExtra("tab")) tab.intValue = i.getIntExtra("tab", 0)
        if (i.hasExtra("ayx_limit")) Job.testLimit = i.getIntExtra("ayx_limit", 0)
        if (BuildConfig.DEBUG && i.hasExtra("ayx_demo")) demoRows = i.getBooleanExtra("ayx_demo", false)
        i.getStringExtra("ayx_search")?.let { pendingSearch.value = it }
    }

    companion object {
        val pendingSearch = mutableStateOf<String?>(null)
    }
}

// ───────────────────────────── 根界面 ─────────────────────────────
@Composable
fun Root(tab: MutableIntState) {
    val discover = remember { DiscoverState() }
    var detail by remember { mutableStateOf<Api.Item?>(null) }
    var series by remember { mutableStateOf<String?>(null) }      // 片库里点开的剧（key）
    var iconPicker by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        // 隐藏浏览器垫在最底下：有真实大小（网页才正常加载），被界面完全盖住
        AndroidView(factory = { ctx ->
            FrameLayout(ctx).apply {
                val w = App.fetcher.web
                (w.parent as? ViewGroup)?.removeView(w)
                addView(w)
                App.fetcher.onWebRecreated = {
                    removeAllViews(); addView(App.fetcher.web)
                }
            }
        }, modifier = Modifier.fillMaxSize())

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),     // 状态栏留白由各页面自己处理
            bottomBar = {
                NavigationBar {
                    val items = listOf(
                        Triple("发现", Icons.Default.Explore, 0), Triple("下载", Icons.Default.Download, 1),
                        Triple("片库", Icons.Default.VideoLibrary, 2), Triple("设置", Icons.Default.Settings, 3),
                    )
                    for ((label, icon, i) in items) {
                        NavigationBarItem(
                            selected = tab.intValue == i,
                            onClick = { tab.intValue = i; if (i != 0) detail = null; if (i != 2) series = null; iconPicker = false },
                            icon = {
                                if (i == 1 && App.downloads.active().isNotEmpty()) BadgedBox(badge = { Badge() }) { Icon(icon, label) }
                                else Icon(icon, label)
                            },
                            label = { Text(label) },
                        )
                    }
                }
            },
        ) { pad ->
            Box(Modifier.padding(pad).fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                when {
                    tab.intValue == 0 && detail != null -> DetailScreen(detail!!, onBack = { detail = null })
                    tab.intValue == 0 -> DiscoverScreen(discover, onOpen = { detail = it })
                    tab.intValue == 1 -> DownloadsScreen()
                    tab.intValue == 2 && series != null -> SeriesScreen(series!!, onBack = { series = null })
                    tab.intValue == 2 -> LibraryScreen(onSeries = { series = it })
                    tab.intValue == 3 && iconPicker -> IconPicker(onBack = { iconPicker = false })
                    else -> SettingsScreen(onIcons = { iconPicker = true })
                }
            }
        }
    }
}

// ───────────────────────────── 小组件 ─────────────────────────────
@Composable
fun Cover(url: String, modifier: Modifier, corner: Int = 10) {
    AsyncImage(
        model = Api.coverUrl(url), contentDescription = null, contentScale = ContentScale.Crop,
        modifier = modifier.clip(RoundedCornerShape(corner.dp)).background(Color(0x14000000)),
    )
}

@Composable
fun Card(it: Api.Item, onClick: () -> Unit) {
    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(4.dp)) {
        Box {
            Cover(it.cover, Modifier.fillMaxWidth().aspectRatio(0.7f))
            if (it.status.isNotEmpty()) Text(
                it.status.take(10), color = Color.White, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.BottomStart).padding(5.dp)
                    .background(Color(0xA8000000), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
            if (it.score.isNotEmpty()) Text(
                it.score, color = Color(0xFF241F31), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp)
                    .background(Color(0xFFF5C211), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
        Text(it.title, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 5.dp))
        Text(it.sub, fontSize = 12.sp, color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
        actions = actions,
        windowInsets = WindowInsets.statusBars,
    )
}

fun toast(ctx: android.content.Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

// ───────────────────────────── 发现 ─────────────────────────────
class DiscoverState {
    val scope = CoroutineScope(Dispatchers.Main)
    var query by mutableStateOf("")
    var keyword by mutableStateOf("")
    var cat by mutableIntStateOf(0)
    var sort by mutableIntStateOf(0)
    val items = mutableStateListOf<Api.Item>()
    var total by mutableIntStateOf(0)
    var page by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var hot by mutableStateOf<List<String>>(emptyList())
    private var gen = 0

    init {
        reload()
        scope.launch { hot = withContext(Dispatchers.IO) { Api.hot() } }
    }

    fun search(kw: String) {
        keyword = kw.trim(); query = kw; reload()
    }

    fun reload() {
        gen++; items.clear(); page = 0; total = 0; error = null; loading = false
        more()
    }

    fun more() {
        if (loading || (page > 0 && page * Api.PAGE >= total)) return
        loading = true
        val g = gen
        val p = page + 1
        val kw = keyword
        val cid = Api.CATEGORIES[cat].second
        val ob = Api.SORTS[sort].second
        scope.launch {
            try {
                val (list, n) = withContext(Dispatchers.IO) { if (kw.isNotEmpty()) Api.search(kw, p) else Api.browse(cid, ob, p) }
                if (g != gen) return@launch
                items.addAll(list.filter { n2 -> items.none { it.key == n2.key } }); total = n; page = p
            } catch (e: Exception) {
                if (g == gen) error = e.message ?: "加载失败"
            } finally {
                if (g == gen) loading = false
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiscoverScreen(s: DiscoverState, onOpen: (Api.Item) -> Unit) {
    val focus = LocalFocusManager.current
    val grid = rememberLazyGridState()
    val pending by MainActivity.pendingSearch
    LaunchedEffect(pending) { pending?.let { s.search(it); MainActivity.pendingSearch.value = null } }
    LaunchedEffect(grid, s.items.size) {
        snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
            if (last >= s.items.size - 6) s.more()
        }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
        OutlinedTextField(
            value = s.query, onValueChange = { s.query = it },
            // 手机屏幕窄时长提示会折成两行，所以用短提示，并限制只占一行
            placeholder = { Text("搜索片名、演员", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = { if (s.query.isNotEmpty()) IconButton(onClick = { s.search(""); focus.clearFocus() }) { Icon(Icons.Default.Close, "清除") } },
            singleLine = true, shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { s.search(s.query); focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        )
        if (s.keyword.isEmpty()) {
            LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(Api.CATEGORIES.size) { i ->
                    FilterChip(selected = s.cat == i, onClick = { s.cat = i; s.reload() }, label = { Text(Api.CATEGORIES[i].first) })
                }
                item { Spacer(Modifier.width(8.dp)) }
                items(Api.SORTS.size) { i ->
                    FilterChip(selected = s.sort == i, onClick = { s.sort = i; s.reload() }, label = { Text(Api.SORTS[i].first) },
                        leadingIcon = if (s.sort == i) ({ Icon(Icons.Default.Sort, null, Modifier.size(16.dp)) }) else null)
                }
            }
            if (s.hot.isNotEmpty()) LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                item { Text("热搜", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(end = 4.dp)) }
                items(s.hot) { w -> TextButton(onClick = { s.search(w) }) { Text(w, fontSize = 13.sp) } }
            }
        } else {
            Text("「${s.keyword}」共找到 ${s.total} 个结果", color = Color.Gray, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        when {
            s.error != null && s.items.isEmpty() -> Empty("加载失败", s.error!!) { s.reload() }
            !s.loading && s.items.isEmpty() && s.page > 0 -> Empty("没有找到", "换个关键词试试，比如片名里的两三个字")
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(112.dp), state = grid,
                contentPadding = PaddingValues(8.dp), modifier = Modifier.fillMaxSize(),
            ) {
                items(s.items, key = { it.key }) { Card(it) { onOpen(it) } }
                if (s.loading) item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                }
            }
        }
    }
}

@Composable
fun Empty(title: String, desc: String, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(desc, color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
        if (retry != null) Button(onClick = retry, modifier = Modifier.padding(top = 16.dp)) { Text("重试") }
    }
}

// ───────────────────────────── 详情 ─────────────────────────────
@OptIn(ExperimentalLayoutApi::class, UnstableApi::class)
@Composable
fun DetailScreen(base: Api.Item, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var item by remember(base.key) { mutableStateOf(base) }
    var loading by remember(base.key) { mutableStateOf(true) }
    var err by remember(base.key) { mutableStateOf<String?>(null) }
    var playErr by remember(base.key) { mutableStateOf<String?>(null) }
    var tries by remember { mutableIntStateOf(0) }
    val sel = remember(base.key) { mutableStateListOf<String>() }
    var descOpen by remember { mutableStateOf(false) }
    val known = App.downloads.knownEps(base.key)

    LaunchedEffect(base.key, tries) {
        loading = true; err = null
        try {
            val r = App.fetcher.resolve(base.key, null, detail = true, urgentReq = true)
            item = Api.withDetail(base, r.detail, r.playlist)
            playErr = try { Hls.parsePlay(r.play); null } catch (e: Exception) { e.message }
        } catch (e: Exception) {
            err = e.message ?: "获取失败"
        }
        loading = false
    }

    fun download(eps: List<Api.Ep?>) {
        var n = 0
        for (ep in eps) if (App.downloads.add(item, if (item.serial) ep else null).second) n++
        toast(ctx, if (n > 0) "已加入下载：${item.title}" + (if (item.serial) " 共 $n 集" else "") else "已经在下载列表或片库里了")
    }

    fun stream(ep: Api.Ep?) {
        val (job, _) = App.downloads.add(item, if (item.serial) ep else null)
        if (job.state.value == "完成") { PlayerActivity.open(ctx, listOf(job.id), 0); return }
        App.downloads.startNow(job)
        toast(ctx, "正在准备播放…")
        scope.launch {
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 60_000) {
                if (job.index != null && job.state.value in setOf("下载中", "完成")) { PlayerActivity.open(ctx, listOf(job.id), 0); return@launch }
                if (job.state.value in setOf("失败", "已暂停")) break
                delay(400)
            }
            toast(ctx, "播放准备失败：" + job.error.ifEmpty { "超时" })
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(item.title, onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Cover(item.cover, Modifier.width(124.dp).aspectRatio(0.7f))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(item.title, fontSize = 21.sp, fontWeight = FontWeight.ExtraBold)
                        Text(listOf(item.kind, item.genre, item.region, item.year, item.lang).filter { it.isNotEmpty() }.joinToString(" · "),
                            color = Color.Gray, fontSize = 13.sp)
                        if (item.score.isNotEmpty()) Text("评分 ${item.score}", color = Orange, fontWeight = FontWeight.Bold)
                        val st = listOf(item.status, item.update.let { if (it.isNotEmpty() && !it.startsWith("每")) "每${it}更新" else it })
                            .filter { it.isNotEmpty() }.joinToString(" ")
                        if (st.isNotEmpty()) Text(st, fontSize = 13.sp)
                        if (item.views > 0) Text("%,d 次观看".format(item.views), fontSize = 12.sp, color = Color.Gray)
                    }
                }
            }
            if (item.director.isNotEmpty()) item { Meta("导演", item.director) }
            if (item.stars.isNotEmpty()) item { Meta("主演", item.stars) }
            if (item.desc.isNotEmpty()) item {
                Text(item.desc, fontSize = 14.sp, maxLines = if (descOpen) 100 else 4, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { descOpen = !descOpen })
            }
            item {
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("  正在获取详情和剧集…", color = Color.Gray)
                    }
                    err != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(err!!, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        TextButton(onClick = { tries++ }) { Text("重试") }
                    }
                    playErr != null -> Text("不能下载：$playErr", color = MaterialTheme.colorScheme.error)
                    item.serial -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(onClick = { download(item.episodes.filter { it.key in sel }) }, enabled = sel.isNotEmpty()) {
                            Text(if (sel.isEmpty()) "下载所选" else "下载所选 ${sel.size} 集")
                        }
                        OutlinedButton(onClick = { download(item.episodes) }) { Text("下载全部 ${item.episodes.size} 集") }
                        OutlinedButton(onClick = { stream(item.episodes.firstOrNull { it.key in sel } ?: item.episodes.first()) }) {
                            Icon(Icons.Default.PlayArrow, null); Text(if (sel.isEmpty()) "边下边播第 1 集" else "边下边播所选")
                        }
                    }
                    else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { download(listOf(item.episodes.firstOrNull())) }) { Icon(Icons.Default.Download, null); Text(" 下载") }
                        OutlinedButton(onClick = { stream(item.episodes.firstOrNull()) }) { Icon(Icons.Default.PlayArrow, null); Text(" 边下边播") }
                    }
                }
            }
            if (!loading && err == null && item.serial) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("剧集（共 ${item.episodes.size} 集）", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { sel.clear(); sel.addAll(item.episodes.map { it.key }) }) { Text("全选") }
                        TextButton(onClick = { sel.clear() }) { Text("清空") }
                        TextButton(onClick = { sel.clear(); sel.addAll(item.episodes.map { it.key }.filter { it !in known }) }) { Text("未下载") }
                    }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (ep in item.episodes) {
                            val on = ep.key in sel
                            val have = ep.key in known
                            FilterChip(
                                selected = on, onClick = { if (on) sel.remove(ep.key) else sel.add(ep.key) },
                                label = { Text(ep.name.ifEmpty { "?" }) },
                                leadingIcon = if (have) ({ Icon(Icons.Default.CheckCircle, "已下载", tint = Color(0xFF26A269), modifier = Modifier.size(16.dp)) }) else null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun Meta(k: String, v: String) {
    Row { Text(k, color = Color.Gray, fontSize = 13.sp, modifier = Modifier.width(40.dp)); Text(v, fontSize = 13.sp) }
}

// ───────────────────────────── 下载 ─────────────────────────────
@OptIn(UnstableApi::class)
@Composable
fun DownloadsScreen() {
    val ctx = LocalContext.current
    val d = App.downloads
    val list = d.jobs.filter { it.state.value != "完成" } + (if (BuildConfig.DEBUG && demoRows) demoJobs() else emptyList())
    var confirm by remember { mutableStateOf<Job?>(null) }
    var summary by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { while (true) { summary = d.summary(); delay(1000) } }
    Column(Modifier.fillMaxSize()) {
        TopBar("下载") {
            TextButton(onClick = { d.pauseAll() }) { Text("全部暂停") }
            TextButton(onClick = { d.resumeAll() }) { Text("全部继续") }
        }
        if (summary.isNotEmpty()) Text(summary, color = Color.Gray, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp))
        if (list.isEmpty()) Empty("没有进行中的下载", "下载好的视频在「片库」里") else
            LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(list, key = { it.id }) { j -> JobRow(j, onDelete = { confirm = j }, onPlay = {
                    App.downloads.startNow(j)
                    if (j.index != null) PlayerActivity.open(ctx, listOf(j.id), 0) else toast(ctx, "正在获取地址，稍后再点播放")
                }) }
            }
    }
    confirm?.let { j ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("删除下载？") },
            text = { Text("「${j.name}」已下载的部分会被删除，不能恢复。") },
            confirmButton = { TextButton(onClick = { d.remove(j); confirm = null }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
}

@Composable
fun JobRow(j: Job, onDelete: () -> Unit, onPlay: () -> Unit) {
    j.tick.intValue        // 订阅刷新
    val st = j.state.value
    val frac = if (j.total > 0) j.done.toFloat() / j.total else 0f
    // 状态分两行：第一行进度，第二行速度和剩余时间——手机屏幕窄，挤在一行会被截掉
    val (line1, line2) = when {
        (st == "下载中") && j.cancelled -> ("正在暂停…" + if (j.resumeAfter) "（停好后自动继续）" else "") to ""
        st == "下载中" && j.total > 0 -> {
            val left = (j.total - j.done) * (j.bytes.toDouble() / maxOf(j.done, 1)) / maxOf(j.speed, 1.0)
            "${(frac * 100).toInt()}% · ${j.done}/${j.total} 段 · ${Hls.size(j.bytes)}" to
                ("${Hls.size(j.speed.toLong())}/s · " + (if (j.done > 0) "约剩 ${Hls.fmt(left)}" else "正在下第一段…") +
                    if (j.adSeconds > 1) " · 去广告 ${j.adSeconds.toInt()} 秒" else "")
        }
        st == "下载中" -> "正在读取播放列表…" to ""
        st == "获取地址" -> "正在获取播放地址…" to ""
        st == "失败" -> "失败：${j.error}" to ""
        st == "已暂停" -> ("已暂停" + if (j.total > 0) " · ${(frac * 100).toInt()}% · ${j.done}/${j.total} 段" else "") to ""
        st == "等待WiFi" -> "等待连接 WiFi" to "设置里开了「仅 WiFi 下载」"
        else -> "排队中" to ""
    }
    val active = st in setOf("下载中", "获取地址", "排队中", "等待WiFi") && !(j.cancelled && !j.resumeAfter && st == "下载中")
    val small = Modifier.size(40.dp)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x0A000000)).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(j.meta.optString("cover"), Modifier.width(46.dp).aspectRatio(0.7f), 6)
        Column(Modifier.weight(1f).padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(j.name, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = onPlay, enabled = st != "失败", modifier = small) { Icon(Icons.Default.PlayArrow, "边下边播") }
                IconButton(onClick = { App.downloads.toggle(j) }, modifier = small) {
                    Icon(if (active) Icons.Default.Pause else if (st == "失败") Icons.Default.Refresh else Icons.Default.Download,
                        if (active) "暂停" else "继续")
                }
                IconButton(onClick = onDelete, modifier = small) { Icon(Icons.Default.Delete, "删除") }
            }
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().padding(end = 6.dp))
            val color = if (st == "失败") MaterialTheme.colorScheme.error else Color.Gray
            Text(line1, fontSize = 12.sp, color = color, maxLines = if (st == "失败") 3 else 1, overflow = TextOverflow.Ellipsis)
            if (line2.isNotEmpty()) Text(line2, fontSize = 12.sp, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** 仅 debug 版：在下载页放几行假数据，用来在窄屏上检查排版（adb 启动参数 --ez ayx_demo true）。 */
var demoRows = false
private val demoCache by lazy {
    fun job(name: String, st: String, done: Int, total: Int, bytes: Long, speed: Double, ads: Double = 0.0, err: String = "") =
        Job(org.json.JSONObject().put("id", "demo_$name").put("name", name).put("cover", ""), java.io.File("/nonexistent")).apply {
            state.value = st; this.done = done; this.total = total; this.bytes = bytes; this.speed = speed; adSeconds = ads; error = err
        }
    listOf(
        job("梦响年代 第05集", "下载中", 123, 269, 186_000_000, 1_234_000.0),
        job("后宫甄嬛传 第12集（这是一个很长的名字，用来看会不会挤掉按钮）", "下载中", 3, 699, 4_200_000, 987_000.0, 125.0),
        job("以他人之名", "已暂停", 288, 699, 210_000_000, 0.0),
        job("梦响年代 第06集", "失败", 0, 0, 0, 0.0, err = "服务器拒绝了连接（地址可能过期），点「继续」会重新获取地址"),
    )
}
fun demoJobs() = demoCache

// ───────────────────────────── 片库 ─────────────────────────────
fun doneJobs() = App.downloads.jobs.filter { it.state.value == "完成" }
fun epOrder(j: Job) = j.meta.optString("ep_name").toIntOrNull() ?: Int.MAX_VALUE

@OptIn(UnstableApi::class)
@Composable
fun LibraryScreen(onSeries: (String) -> Unit) {
    val ctx = LocalContext.current
    val done = doneJobs()
    val groups = done.groupBy { it.meta.optString("key") }.values.sortedByDescending { g -> g.maxOf { it.meta.optLong("added") } }
    val used = done.sumOf { it.bytes }
    val free = StatFs(App.downloads.root.path).availableBytes
    Column(Modifier.fillMaxSize()) {
        TopBar("片库")
        Text("${done.size} 个视频 · 占用 ${Hls.size(used)} · 剩余空间 ${Hls.size(free)}", color = Color.Gray, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp))
        if (groups.isEmpty()) Empty("片库是空的", "下载完成的视频会出现在这里，点封面就能播放") else
            LazyVerticalGrid(GridCells.Adaptive(112.dp), contentPadding = PaddingValues(8.dp)) {
                items(groups, key = { it.first().meta.optString("key") }) { g ->
                    val j = g.first()
                    val serial = j.meta.optBoolean("serial")
                    val it = Api.Item(key = j.meta.optString("key"), title = j.meta.optString("title"), cover = j.meta.optString("cover"),
                        status = if (serial) "${g.size} 集" else Hls.fmt(j.duration))
                    Card(it.copy(region = if (serial) "已下 ${g.size} 集" else Hls.size(j.bytes))) {
                        if (serial) onSeries(it.key) else PlayerActivity.open(ctx, listOf(j.id), 0)
                    }
                }
            }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun SeriesScreen(key: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val eps = doneJobs().filter { it.meta.optString("key") == key }.sortedWith(compareBy({ epOrder(it) }, { it.meta.optString("ep_name") }))
    var confirm by remember { mutableStateOf<Job?>(null) }
    if (eps.isEmpty()) { LaunchedEffect(Unit) { onBack() }; return }
    val title = eps.first().meta.optString("title")
    Column(Modifier.fillMaxSize()) {
        TopBar(title, onBack) {
            TextButton(onClick = {
                // 从第一集没看完的开始连播
                val i = eps.indexOfFirst { App.settings.getPos(it.id) > 0 }.let { if (it < 0) 0 else it }
                PlayerActivity.open(ctx, eps.map { it.id }, i)
            }) { Icon(Icons.Default.PlayArrow, null); Text("连续播放") }
        }
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(eps, key = { it.id }) { j ->
                val pos = App.settings.getPos(j.id)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0x0A000000))
                        .clickable { PlayerActivity.open(ctx, eps.map { it.id }, eps.indexOf(j)) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.PlayCircle, null, tint = Orange)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(Api.Ep("", j.meta.optString("ep_name")).label, fontWeight = FontWeight.Bold)
                        Text(Hls.fmt(j.duration) + " · " + Hls.size(j.bytes) + (if (pos > 5000) " · 看到 ${Hls.fmt(pos / 1000.0)}" else ""),
                            fontSize = 12.sp, color = Color.Gray)
                    }
                    IconButton(onClick = { confirm = j }) { Icon(Icons.Default.Delete, "删除") }
                }
            }
        }
    }
    confirm?.let { j ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("删除这一集？") },
            text = { Text("「${j.name}」会从手机里删除，不能恢复。") },
            confirmButton = { TextButton(onClick = { App.downloads.remove(j); confirm = null }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
}

// ───────────────────────────── 设置 ─────────────────────────────
@Composable
fun SettingsScreen(onIcons: () -> Unit) {
    val s = App.settings
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        TopBar("设置")
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item { Group("图标") }
            item {
                val cur = IconList.ALL.firstOrNull { it.first == s.icon } ?: IconList.ALL.first()
                Row(Modifier.fillMaxWidth().clickable(onClick = onIcons).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(cur.second), null, Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)))
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text("更换桌面图标", fontSize = 16.sp)
                        Text("共 ${IconList.ALL.size} 个可选（含 ${IconList.ALL.size - 1} 个坤坤图标）", fontSize = 13.sp, color = Color.Gray)
                    }
                    Icon(Icons.Default.ChevronRight, null)
                }
            }
            item { Group("广告") }
            item { SwitchRow("自动跳过开头广告", "不下载片头贴片广告，以及视频流开头插入的广告段", s.skipStart) { s.skipStart = it } }
            item { SwitchRow("自动跳过片中广告", "识别并去掉视频流中间插入的广告段", s.skipMid) { s.skipMid = it } }
            item { Text("只影响之后开始下载的视频", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
            item { Group("下载") }
            item { Stepper("同时下载", "同时进行的下载任务数", s.concurrent, 1, 5) { s.concurrent = it; App.downloads.pump() } }
            item { Stepper("每个任务的线程数", "越多越快，网络不稳时可调小", s.threads, 2, 16) { s.threads = it } }
            item { SwitchRow("仅 WiFi 下载", "用流量时先不下载（边下边播不受影响）", s.wifiOnly) { s.wifiOnly = it; App.downloads.pump() } }
            item { SwitchRow("下载完成时通知", "在通知栏提醒", s.notify) { s.notify = it } }
            item { Group("播放") }
            item { SwitchRow("记住播放进度", "下次从上次的位置继续", s.rememberPos) { s.rememberPos = it } }
            item { SwitchRow("自动播放下一集", "一集放完接着放下一集", s.autoNext) { s.autoNext = it } }
            item { Group("关于") }
            item {
                val v = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
                Text("爱壹夏 $v\n爱壹帆（kubb.tv）的纯净客户端：搜索、看信息、下载，用自带播放器观看，支持边下边播。仅供个人离线观看。\n" +
                    "视频保存在：${App.downloads.root.path}",
                    fontSize = 13.sp, color = Color.Gray, modifier = Modifier.padding(horizontal = 16.dp))
            }
        }
    }
}

@Composable
fun Group(t: String) = Text(t, color = Orange, fontWeight = FontWeight.Bold, fontSize = 14.sp,
    modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 4.dp))

@Composable
fun SwitchRow(title: String, sub: String, v: Boolean, on: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { on(!v) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 16.sp); Text(sub, fontSize = 13.sp, color = Color.Gray) }
        Switch(checked = v, onCheckedChange = on)
    }
}

@Composable
fun Stepper(title: String, sub: String, v: Int, lo: Int, hi: Int, on: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 16.sp); Text(sub, fontSize = 13.sp, color = Color.Gray) }
        IconButton(onClick = { if (v > lo) on(v - 1) }, enabled = v > lo) { Icon(Icons.Default.Remove, "减") }
        Text("$v", fontSize = 16.sp, modifier = Modifier.width(28.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        IconButton(onClick = { if (v < hi) on(v + 1) }, enabled = v < hi) { Icon(Icons.Default.Add, "加") }
    }
}

@Composable
fun IconPicker(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    var pick by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val cur = App.settings.icon
    Column(Modifier.fillMaxSize()) {
        TopBar("更换图标", onBack)
        Text("点一下选择；换好后回到桌面，图标可能要几秒才会更新。", color = Color.Gray, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp))
        LazyVerticalGrid(GridCells.Adaptive(76.dp), contentPadding = PaddingValues(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(IconList.ALL, key = { it.first }) { ic ->
                val on = ic.first == cur
                Image(
                    painterResource(ic.second), null,
                    Modifier.aspectRatio(1f).clip(RoundedCornerShape(18.dp))
                        .then(if (on) Modifier.border(3.dp, Orange, RoundedCornerShape(18.dp)) else Modifier)
                        .clickable { pick = ic },
                )
            }
        }
    }
    pick?.let { ic ->
        AlertDialog(onDismissRequest = { pick = null },
            icon = { Image(painterResource(ic.second), null, Modifier.size(96.dp).clip(CircleShape)) },
            title = { Text("换成这个图标？") },
            text = { Text("桌面上的「爱壹夏」会换成这个图标。部分手机换图标时会把 App 关掉一下，重新打开即可。") },
            confirmButton = {
                TextButton(onClick = {
                    IconSwitcher.apply(ctx, ic.first); pick = null; toast(ctx, "图标已更换")
                }) { Text("更换") }
            },
            dismissButton = { TextButton(onClick = { pick = null }) { Text("取消") } })
    }
}
