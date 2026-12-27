package app.aiyixia.remote

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.aiyixia.Api
import app.aiyixia.Watched
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

enum class Link { Idle, Searching, Ok, Off, Auth, Installing }

/** 投影仪上现在的情况。 */
data class Status(
    val fg: Boolean = false, val vol: Int = 0, val maxVol: Int = 100, val speed: Float = 1f, val hist: Int = -1, val verify: Boolean = false,
    val key: String = "", val title: String = "", val cover: String = "", val epName: String = "", val epKey: String = "",
    val index: Int = 0, val count: Int = 0, val pos: Long = 0, val dur: Long = 0, val playing: Boolean = false, val loading: Boolean = false, val error: String = "",
)

/** 经 WiFi ADB 连投影仪：装 / 更新 / 打开投影仪上的爱壹夏，发命令，读状态。 */
class Projector(private val ctx: Context) {
    private val scope = MainScope()
    private val prefs = ctx.getSharedPreferences("remote", Context.MODE_PRIVATE)
    private val adb = Adb(ctx.filesDir)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(1)

    var host by mutableStateOf(prefs.getString("host", "")!!)
        private set
    var link by mutableStateOf(Link.Searching)
        private set
    var note by mutableStateOf("")
    var status by mutableStateOf(Status())
        private set
    var history by mutableStateOf<List<Watched>>(emptyList())
        private set
    /** 刚点的片，投影仪还没开始放 */
    var pending by mutableStateOf<Api.Item?>(null)
        private set
    private var poll: Job? = null
    private var connecting = false
    private var volWant: Int? = null

    /** 用投影仪放（true），还是断开投影仪、在平板上放（false）。 */
    var enabled by mutableStateOf(prefs.getBoolean("useProjector", true))
        private set

    fun use(on: Boolean) {
        if (on == enabled) return
        enabled = on
        prefs.edit().putBoolean("useProjector", on).apply()
        if (on) resume() else {
            pause()
            pending = null
            // 只断开连接，投影仪上正在放的不受影响
            scope.launch { withContext(io) { adb.close() }; if (!enabled) { status = Status(); link = Link.Idle; note = "" } }
        }
    }

    fun resume() {
        if (!enabled) { link = Link.Idle; return }
        if (!adb.connected) connect()
        poll?.cancel()
        poll = scope.launch {
            while (true) {
                delay(1000)
                if (link == Link.Ok && adb.connected) send(JSONObject().put("cmd", "status"))
            }
        }
    }

    fun pause() { poll?.cancel(); poll = null }

    // ── 连接 ──
    fun connect() {
        if (connecting || !enabled) return
        connecting = true
        scope.launch {
            withContext(io) { try { if ((host.isNotEmpty() && doConnect(host)) || search()) prepare() } catch (e: Exception) { lost(e) } }
            connecting = false
            if (!enabled) { withContext(io) { adb.close() }; link = Link.Idle; note = "" }
        }
    }

    private fun doConnect(h: String): Boolean {
        link = Link.Searching
        note = "正在连投影仪…"
        // 连上了却迟迟没有回应：投影仪正在问「允许 USB 调试吗」
        val hint = scope.launch { delay(2500); if (link == Link.Searching && adb.connected) { link = Link.Auth; note = "请在投影仪上选「允许」（勾上一律允许）" } }
        return try {
            adb.connect(h)
            note = ""
            true
        } catch (e: Exception) {
            adb.close(); link = Link.Off; note = "投影仪没连上"
            false
        } finally { hint.cancel() }
    }

    /** 在平板所在的 WiFi 里找开着调试端口的投影仪；有好几台时优先装了爱壹夏的那台。 */
    private fun search(): Boolean {
        link = Link.Searching
        note = "正在找投影仪…"
        val mine = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
        }.getOrNull()
        if (mine == null) { link = Link.Off; note = "平板没连 WiFi"; return false }
        val prefix = mine.substringBeforeLast('.')
        val found = runBlocking {
            coroutineScope {
                (1..254).map { "$prefix.$it" }.filter { it != mine }.map { ip ->
                    async(Dispatchers.IO) { try { Socket().use { it.connect(InetSocketAddress(ip, 5555), 700) }; ip } catch (e: Exception) { null } }
                }.awaitAll().filterNotNull()
            }
        }
        for (ip in found) {
            if (!doConnect(ip)) continue
            val tv = runCatching { adb.shell("getprop ro.build.characteristics; pm path $TV") }.getOrDefault("")
            if (found.size == 1 || tv.contains("tv") || tv.contains("package:")) {
                host = ip
                prefs.edit().putString("host", ip).apply()
                return true
            }
            adb.close()
        }
        link = Link.Off
        note = "没找到投影仪：它开着吗？和平板连的是同一个 WiFi 吗？"
        return false
    }

    /** 投影仪上没有爱壹夏、或者版本旧：用随身带的安装包装上。 */
    private fun prepare() {
        val have = Regex("versionCode=(\\d+)").find(adb.shell("dumpsys package $TV | grep versionCode"))?.groupValues?.get(1)?.toIntOrNull() ?: 0
        // 正开着片子（包括暂停）时不更新：更新会把它关掉。下次连接时再更新
        val busy = have > 0 && try { JSONObject(adb.request(SERVICE, """{"cmd":"status"}""")).has("key") } catch (e: Adb.NoService) { false }
        if (have < BuildConfig.VERSION_CODE && !busy) {
            link = Link.Installing
            note = if (have == 0) "正在给投影仪装爱壹夏…" else "正在更新投影仪上的爱壹夏…"
            val apk = File(ctx.cacheDir, "tv.apk")
            ctx.assets.open("tv.apk").use { i -> apk.outputStream().use { i.copyTo(it) } }
            val r = adb.install(apk)
            apk.delete()
            if (!r.contains("Success")) { link = Link.Off; note = "投影仪上没装成功：${r.take(80)}"; return }
        }
        link = Link.Ok
        note = ""
        // 应用没开着时没有状态可读，历史记录等它打开后再取
        try { apply(adb.request(SERVICE, """{"cmd":"status","history":true}""")) } catch (e: Adb.NoService) { }
    }

    fun saveHost(h: String) {
        host = h.trim()
        prefs.edit().putString("host", host).apply()
        scope.launch(io) { adb.close() }.invokeOnCompletion { scope.launch { connect() } }
    }

    private fun lost(e: Exception) {
        if (!enabled) { adb.close(); return }
        Log.w("AyxRemote", "projector", e)
        adb.close()
        link = Link.Off
        note = "投影仪没连上"
    }

    // ── 命令 ──
    private fun apply(text: String) {
        val o = JSONObject(text)
        val f = o.optString("fail")
        if (f.isNotEmpty()) { Log.w("AyxRemote", "projector refused: $f"); return }
        val old = status.hist
        val s = Status(
            o.optBoolean("fg"), o.optInt("vol"), o.optInt("maxVol", 100), o.optDouble("speed", 1.0).toFloat(), o.optInt("hist"), o.optBoolean("verify"),
            o.optString("key"), o.optString("title"), o.optString("cover"), o.optString("epName"), o.optString("epKey"),
            o.optInt("index"), o.optInt("count"), o.optLong("pos"), o.optLong("dur"), o.optBoolean("playing"), o.optBoolean("loading"), o.optString("error"),
        )
        o.optJSONArray("history")?.let { a ->
            history = (0 until a.length()).map { a.getJSONObject(it) }.map {
                Watched(Api.itemOf(it.getJSONObject("item")), it.optString("epKey"), it.optString("epName"), it.optLong("pos"), it.optLong("dur"))
            }
        }
        status = s
        if (pending != null && pending?.key == s.key) pending = null
        if (s.hist != old && !o.has("history")) scope.launch { send(JSONObject().put("cmd", "status").put("history", true)) }
    }

    /** 发一条命令。应用没开着时什么也不做（查状态）；连接断了就重连一次。 */
    private suspend fun send(c: JSONObject): Unit = withContext(io) {
        if (!enabled) return@withContext
        try {
            if (!adb.connected && !doConnect(host)) return@withContext
            link = Link.Ok
            apply(adb.request(SERVICE, c.toString()))
        } catch (e: Adb.NoService) {
            if (status.key.isNotEmpty() || status.fg) status = Status(hist = status.hist)
        } catch (e: Exception) { lost(e) }
    }

    private fun cmd(name: String, fill: JSONObject.() -> Unit = {}) { scope.launch { send(JSONObject().put("cmd", name).apply(fill)) } }

    /** 在投影仪上放。应用没打开就先打开（投影仪黑屏时也叫醒）。 */
    fun play(item: Api.Item, ep: String? = null, pos: Long? = null): Boolean {
        if (link != Link.Ok) { if (link == Link.Off) connect(); return false }
        pending = item
        val c = JSONObject().put("cmd", "play").put("item", item.toJson()).put("ep", ep ?: "")
            .put("eps", JSONArray(item.episodes.map { JSONObject().put("k", it.key).put("n", it.name) }))
        if (pos != null) c.put("pos", pos)
        scope.launch {
            withContext(io) {
                try {
                    val on = try { JSONObject(adb.request(SERVICE, """{"cmd":"status"}""")).optBoolean("fg") } catch (e: Adb.NoService) { false }
                    if (!on) adb.shell("input keyevent 224; am start -n $TV/.MainActivity")
                    val end = System.currentTimeMillis() + 20_000
                    while (true) {
                        try { apply(adb.request(SERVICE, c.toString())); break } catch (e: Adb.NoService) {
                            if (System.currentTimeMillis() > end) throw e
                            Thread.sleep(400)
                        }
                    }
                } catch (e: Exception) { pending = null; lost(e) }
            }
        }
        return true
    }

    /** 从平板转到投影仪：先连上，再从同一位置接着放。连不上时返回原因。 */
    suspend fun takeOver(item: Api.Item, ep: String?, pos: Long): String? {
        use(true)
        val end = System.currentTimeMillis() + 70_000            // 第一次连接要等人在投影仪上点「允许」
        delay(300)
        while (link != Link.Ok) {
            if (!enabled) return "已取消"
            if ((link == Link.Off && !connecting) || System.currentTimeMillis() > end) return note.ifEmpty { "投影仪没连上" }
            delay(200)
        }
        return if (play(item, ep, pos)) null else note.ifEmpty { "投影仪没连上" }
    }

    fun episode(i: Int) = cmd("episode") { put("index", i) }
    fun playPause() { val on = !status.playing; status = status.copy(playing = on); cmd(if (on) "resume" else "pause") }
    fun seek(ms: Long) { status = status.copy(pos = ms); cmd("seek") { put("ms", ms) } }
    fun seekBy(ms: Long) = cmd("seekBy") { put("ms", ms) }
    fun next() = cmd("next")
    fun prev() = cmd("prev")
    fun retry() = cmd("resume")
    fun stop() { pending = null; cmd("stop") }
    fun speed(v: Float) { status = status.copy(speed = v); cmd("speed") { put("v", v.toDouble()) } }
    fun forget(key: String) = cmd("forget") { put("key", key) }

    /** 拖音量时只发最新的值，不排队。 */
    fun volume(v: Int) {
        status = status.copy(vol = v)
        val busy = volWant != null
        volWant = v
        if (busy) return
        scope.launch {
            var sent: Int? = null
            while (volWant != sent) { val w = volWant!!; send(JSONObject().put("cmd", "volume").put("v", w)); sent = w }
            volWant = null
        }
    }

    companion object {
        const val TV = "app.aiyixia.tv"
        const val SERVICE = "localabstract:aiyixia-tv"
    }
}
