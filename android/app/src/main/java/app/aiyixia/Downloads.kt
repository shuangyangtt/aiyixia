package app.aiyixia

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一个视频（电影或一集）的下载。分片存在自己的文件夹里：
 * - 暂停 / 重启 App 后跳过已下好的分片（续传）
 * - 播放器要某个分片时 [request] 会把它和后面的分片提到最前面下载（边下边播）
 * - 下完不合并：index.json 记下分片顺序、时长、分段和密钥，播放时由 [AyxDataSource] 拼成本地 HLS
 */
class Job(val meta: JSONObject, val dir: File) {
    val id: String get() = meta.getString("id")
    val name: String get() = meta.getString("name")

    val state = mutableStateOf("排队中")      // 排队中/等待WiFi/获取地址/下载中/完成/已暂停/失败
    val tick = mutableIntStateOf(0)            // 界面刷新用
    @Volatile var error = ""
    @Volatile var done = 0
    @Volatile var total = 0
    @Volatile var bytes = 0L
    @Volatile var speed = 0.0
    @Volatile var adSeconds = 0.0
    @Volatile var duration = 0.0
    @Volatile var focus = 0
    @Volatile var urgent = false
    var resumeAfter = false
    var reqId = 0                              // 每次获取地址 +1，过期的结果直接丢掉

    private val lock = Object()
    private var cancel = AtomicBoolean(false)
    private var thread: Thread? = null
    private val ready = HashSet<Int>()           // 已下好的位置（index 里的第几个）

    /** index.json：本地播放列表的定义。 */
    var index: JSONObject? = null
        private set

    val cancelled get() = cancel.get()
    fun segFile(pos: Int) = File(dir, "%05d.ts".format(pos))

    init {
        val f = File(dir, "index.json")
        if (f.exists()) try {
            index = JSONObject(f.readText())
            readIndexStats()
        } catch (e: Exception) { /* 坏了就重新下 */ }
    }

    private fun readIndexStats() {
        val idx = index ?: return
        val segs = idx.getJSONArray("segs")
        total = segs.length()
        duration = (0 until total).sumOf { segs.getJSONObject(it).getDouble("d") }
        adSeconds = idx.optDouble("ads", 0.0)
        synchronized(lock) {
            ready.clear()
            for (p in 0 until total) if (segFile(p).exists()) ready += p
            done = ready.size
        }
        bytes = (0 until total).sumOf { segFile(it).let { f -> if (f.exists()) f.length() else 0L } }
    }

    fun isReady(pos: Int) = synchronized(lock) { pos in ready }

    /** 播放器要第 pos 个分片：没下好就等，并让下载线程优先下它。 */
    fun request(pos: Int, timeoutMs: Long = 120_000): File? {
        val f = segFile(pos)
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            if (pos !in ready) focus = pos
            while (pos !in ready) {
                val st = state.value
                if (st != "下载中" && st != "获取地址" && st != "排队中") return if (f.exists()) f else null
                if (System.currentTimeMillis() > end) return null
                lock.wait(1000)
            }
        }
        return f
    }

    fun start(r: Fetcher.Resolved, skipStart: Boolean, skipMid: Boolean, threads: Int, onChange: (Job) -> Unit) {
        cancel = AtomicBoolean(false)
        error = ""
        val c = cancel
        thread = Thread {
            try {
                run(r, skipStart, skipMid, threads, c, onChange)
            } catch (e: Hls.Cancelled) {
                setState("已暂停", onChange)
            } catch (e: Exception) {
                Log.w("AyxJob", "failed", e)
                if (e !is WorkerFailed && c.get()) setState("已暂停", onChange) else {
                    var msg = e.message ?: e.javaClass.simpleName
                    if (msg.contains("reset", true) || msg.contains("403") || msg.contains("HTTP 4"))
                        msg = "服务器拒绝了连接（地址可能过期），点「继续」会重新获取地址"
                    error = msg
                    setState("失败", onChange)
                }
            }
        }.apply { name = "job-$id"; start() }
    }

    fun pause() {
        cancel.set(true)
        synchronized(lock) { lock.notifyAll() }
    }

    fun setState(s: String, onChange: (Job) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            state.value = s
            synchronized(lock) { lock.notifyAll() }
            onChange(this)
        }
    }

    private fun run(r: Fetcher.Resolved, skipStart: Boolean, skipMid: Boolean, threads: Int, c: AtomicBoolean, onChange: (Job) -> Unit) {
        setState("下载中", onChange)
        val play = Hls.parsePlay(r.play)
        val extra = Hls.tokenParams(r.playUrl)
        val pl = Hls.loadPlaylist(play.m3u8) { c.get() }
        val sel = pl.selected(skipStart, skipMid).let { s -> if (testLimit > 0) s.take(testLimit) else s }
        dir.mkdirs()
        // 和上次下载的分片对得上（同一个 m3u8 路径、同样的分片）才续传，否则清空重来
        val old = index
        val sameSource = old != null && old.optString("src") == pl.url.substringBefore("?") && old.getJSONArray("segs").length() == sel.size
        if (!sameSource) dir.listFiles()?.forEach { if (it.name.endsWith(".ts") || it.name.startsWith("key") || it.name.startsWith("ad")) it.delete() }
        // 密钥
        val keyFiles = HashMap<String, String>()
        for ((_, kv) in pl.keys) {
            val kurl = kv.second ?: continue
            if (kurl in keyFiles) continue
            val kf = File(dir, "key${keyFiles.size}.bin")
            if (!kf.exists()) kf.writeBytes(Hls.fetch(Hls.addParams(kurl, extra), { c.get() }))
            keyFiles[kurl] = kf.name
        }
        // 片头贴片广告（「跳过开头广告」关闭时才下）
        val pre = JSONArray()
        if (!skipStart) play.preroll.forEachIndexed { k, u ->
            val af = File(dir, "ad$k.mp4")
            try {
                if (!af.exists()) af.writeBytes(Hls.fetch(u, { c.get() }, 2))
                pre.put(af.name)
            } catch (e: Hls.Cancelled) { throw e } catch (e: Exception) { }
        }
        // 本地播放列表
        val segs = JSONArray()
        var prev = -1
        sel.forEachIndexed { p, i ->
            val o = JSONObject().put("d", pl.durations[i])
            if (prev >= 0 && (i != prev + 1 || pl.groups[i] != pl.groups[prev])) o.put("disc", true)
            pl.keys[i]?.let { (line, kurl) -> o.put("key", line).put("keyFile", kurl?.let { keyFiles[it] } ?: "") }
            segs.put(o)
            prev = i
        }
        val ads = pl.duration - pl.selected(skipStart, skipMid).sumOf { pl.durations[it] }
        val idx = JSONObject().put("src", pl.url.substringBefore("?")).put("segs", segs).put("ads", ads).put("preroll", pre)
        File(dir, "index.json").writeText(idx.toString())
        index = idx
        readIndexStats()
        Handler(Looper.getMainLooper()).post { onChange(this) }

        // 并行下载，优先播放器等着的位置
        val pending = ArrayList<Int>()
        synchronized(lock) { for (p in 0 until total) if (p !in ready) pending += p }
        val t0 = System.currentTimeMillis()
        val win = ArrayDeque<Pair<Long, Int>>()
        var failure: Exception? = null
        fun nextPos(): Int? = synchronized(lock) {
            if (pending.isEmpty()) return null
            val best = pending.filter { it >= focus }.minOrNull() ?: pending.min()
            pending.remove(best)
            best
        }
        val workers = (0 until maxOf(1, threads)).map {
            Thread {
                while (!c.get()) {
                    val p = nextPos() ?: break
                    try {
                        val data = Hls.fetch(Hls.addParams(pl.segments[sel[p]], extra), { c.get() })
                        val tmp = File(dir, segFile(p).name + ".part")
                        tmp.writeBytes(data)
                        tmp.renameTo(segFile(p))
                        synchronized(lock) {
                            ready += p
                            done = ready.size
                            bytes += data.size
                            val now = System.currentTimeMillis()
                            win.addLast(now to data.size)
                            while (win.isNotEmpty() && now - win.first().first > 6000) win.removeFirst()
                            val span = if (win.size > 1) maxOf(now - win.first().first, 1000) else maxOf(now - t0, 1000)
                            speed = win.sumOf { it.second } * 1000.0 / span
                            lock.notifyAll()
                        }
                    } catch (e: Hls.Cancelled) {
                        break
                    } catch (e: Exception) {
                        synchronized(lock) { if (failure == null) failure = e }
                        c.set(true)
                        break
                    }
                }
            }.apply { start() }
        }
        workers.forEach { it.join() }
        failure?.let { throw WorkerFailed(it.message ?: it.javaClass.simpleName) }
        if (c.get()) throw Hls.Cancelled()
        speed = 0.0
        setState("完成", onChange)
    }

    class WorkerFailed(msg: String) : Exception(msg)

    companion object {
        /** 自测用：只下前 N 个分片（adb 启动时 --ei ayx_limit N）。 */
        @Volatile var testLimit = 0
    }

    fun deleteFiles() {
        pause()
        dir.deleteRecursively()
    }
}

/** 下载列表：排队、同时下载数、保存 / 恢复、通知。 */
class Downloads(private val ctx: Context) {
    val jobs = mutableStateListOf<Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    val root: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "videos").apply { mkdirs() }
    private val listFile = File(ctx.filesDir, "jobs.json")

    init {
        main.postDelayed(object : Runnable {
            override fun run() {
                for (j in jobs) if (j.state.value == "下载中" || j.state.value == "获取地址") j.tick.intValue++
                main.postDelayed(this, 700)
            }
        }, 700)
    }

    fun find(key: String, ep: String?) = jobs.firstOrNull { it.id == jobId(key, ep) }
    fun jobId(key: String, ep: String?) = "${key}_${ep ?: "m"}"
    fun knownEps(key: String) = jobs.filter { it.meta.optString("key") == key && it.state.value != "失败" }
        .map { it.meta.optString("ep_key") }.toSet()

    fun load() {
        if (!listFile.exists()) return
        try {
            val arr = JSONArray(listFile.readText())
            for (k in 0 until arr.length()) {
                val m = arr.getJSONObject(k)
                val j = Job(m, File(root, m.getString("id")))
                var st = m.optString("state", "排队中")
                if (st == "完成" && j.index == null) continue
                if (st !in setOf("完成", "已暂停", "失败")) st = "排队中"
                j.state.value = st
                j.error = m.optString("error")
                jobs += j
            }
        } catch (e: Exception) {
            Log.w("AyxDownloads", "load failed", e)
        }
        main.post { pump() }
    }

    fun save() {
        val arr = JSONArray()
        for (j in jobs) {
            val m = JSONObject(j.meta.toString())
            val st = j.state.value
            m.put("state", if (st in setOf("完成", "已暂停", "失败")) st else "排队中")
            m.put("error", j.error)
            arr.put(m)
        }
        listFile.writeText(arr.toString())
    }

    /** 加入下载；已经在列表里就返回原来的任务。 */
    fun add(item: Api.Item, ep: Api.Ep?): Pair<Job, Boolean> {
        find(item.key, ep?.key)?.let { return it to false }
        val id = jobId(item.key, ep?.key)
        val m = JSONObject().put("id", id).put("key", item.key).put("ep_key", ep?.key ?: "")
            .put("ep_name", ep?.name ?: "").put("title", item.title).put("cover", item.cover)
            .put("name", item.title + (ep?.let { " ${it.label}" } ?: "")).put("added", System.currentTimeMillis())
            .put("serial", ep != null)
        val j = Job(m, File(root, id))
        jobs += j
        save()
        pump()
        return j to true
    }

    private fun metered(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm?.isActiveNetworkMetered ?: false
    }

    fun active() = jobs.filter { it.state.value in setOf("获取地址", "下载中") }

    fun pump() {
        val limit = App.settings.concurrent
        var running = active().size
        val blocked = App.settings.wifiOnly && metered()
        for (j in jobs) {
            if (running >= limit) break
            if (j.state.value == "排队中" || j.state.value == "等待WiFi") {
                if (blocked && !j.urgent) { j.state.value = "等待WiFi"; continue }
                start(j); running++
            }
        }
        if (active().isNotEmpty()) DownloadService.start(ctx)
    }

    fun start(j: Job) {
        j.state.value = "获取地址"
        j.reqId++
        val rid = j.reqId
        j.tick.intValue++
        DownloadService.start(ctx)
        val urgent = j.urgent
        scope.launch {
            try {
                val r = App.fetcher.resolve(j.meta.getString("key"), j.meta.optString("ep_key").ifEmpty { null }, urgentReq = urgent)
                // 等地址时被暂停 / 删除了，或者暂停后又继续、已经发了新的请求：这次的结果作废
                if (j.state.value != "获取地址" || j.reqId != rid) return@launch
                val s = App.settings
                j.start(r, s.skipStart, s.skipMid, s.threads) { onChange(it) }
            } catch (e: Exception) {
                if (j.state.value != "获取地址" || j.reqId != rid) return@launch
                j.error = e.message ?: "获取失败"
                j.state.value = "失败"
                onChange(j)
            }
        }
    }

    private fun onChange(j: Job) {
        j.tick.intValue++
        val st = j.state.value
        if (st == "已暂停" && j.resumeAfter) {
            j.resumeAfter = false
            j.state.value = "排队中"
        }
        if (st == "完成") notifyDone(j)
        if (st in setOf("完成", "失败", "已暂停")) pump()
        save()
    }

    fun toggle(j: Job) {
        when (j.state.value) {
            "下载中", "获取地址" -> {
                if (j.cancelled && j.state.value == "下载中") { j.resumeAfter = !j.resumeAfter; j.tick.intValue++; return }
                if (j.state.value == "获取地址") j.state.value = "已暂停"
                j.pause()
            }
            "排队中", "等待WiFi" -> j.state.value = "已暂停"
            "已暂停", "失败" -> { j.state.value = "排队中"; pump() }
        }
        j.tick.intValue++
        save()
    }

    fun remove(j: Job) {
        j.state.value = "已移除"
        j.deleteFiles()
        jobs.remove(j)
        save()
        pump()
    }

    fun pauseAll() = jobs.toList().forEach { if (it.state.value in setOf("下载中", "获取地址", "排队中", "等待WiFi")) toggle(it) }
    fun resumeAll() {
        jobs.forEach { if (it.state.value in setOf("已暂停", "失败")) it.state.value = "排队中" }
        pump()
    }

    /** 边下边播：没开始的任务马上开始（不占排队名额）。 */
    fun startNow(j: Job) {
        if (j.state.value in setOf("排队中", "已暂停", "失败", "等待WiFi")) {
            j.urgent = true
            start(j)
        }
    }

    private fun notifyDone(j: Job) {
        if (!App.settings.notify) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val pi = android.app.PendingIntent.getActivity(
            ctx, 1, Intent(ctx, MainActivity::class.java).putExtra("tab", 2),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(ctx, App.CH_DONE).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("下载完成").setContentText(j.name).setAutoCancel(true).setContentIntent(pi).build()
        try {
            nm.notify(j.id.hashCode(), n)
        } catch (e: SecurityException) { }
    }

    fun summary(): String {
        val act = jobs.filter { it.state.value == "下载中" }
        val sp = act.sumOf { it.speed }
        val q = jobs.count { it.state.value in setOf("排队中", "等待WiFi", "获取地址") }
        val d = jobs.count { it.state.value == "完成" }
        return listOfNotNull(
            if (act.isNotEmpty()) "${act.size} 个下载中 · ${Hls.size(sp.toLong())}/s" else null,
            if (q > 0) "$q 个排队" else null, if (d > 0) "$d 个已完成" else null,
        ).joinToString("   ").ifEmpty { if (jobs.isEmpty()) "" else "没有进行中的下载" }
    }

    @Suppress("unused") private val sdk = Build.VERSION.SDK_INT
}
