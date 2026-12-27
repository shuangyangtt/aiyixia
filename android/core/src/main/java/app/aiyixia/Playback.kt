package app.aiyixia

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

val SPEEDS = listOf(1f, 1.25f, 1.5f, 2f, 3f, 4f)

/** 边看边放的播放核心：投影仪版和平板都用它；投影仪上，遥控器界面和平板的控制通道操作的是同一个。全部在主线程上用。 */
@OptIn(UnstableApi::class)
class Playback(private val ctx: Context, private val store: Store, private val fetcher: Fetcher, private val version: Int = 0) {
    private val scope = MainScope()
    private val audio = ctx.getSystemService(AudioManager::class.java)

    var historyTick by mutableIntStateOf(0)
    var foreground = false

    // ── 正在放的 ──
    var item by mutableStateOf<Api.Item?>(null)          // 不为空 = 播放页开着
    var epIndex by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var playing by mutableStateOf(false)                 // 想放（没暂停）
    var error by mutableStateOf<String?>(null)
    var pos by mutableLongStateOf(0)
    var dur by mutableLongStateOf(0)
    var buffered by mutableLongStateOf(0)
    var speed by mutableFloatStateOf(store.speed)
    var notice by mutableStateOf<String?>(null)

    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    private var gen = 0
    private var retried = false
    private var lastSaved = 0L

    val ep: Api.Ep? get() = item?.episodes?.getOrNull(epIndex)
    val epLabel get() = item?.takeIf { it.serial }?.let { ep?.label } ?: ""
    val hasNext get() = item?.let { epIndex + 1 < it.episodes.size } ?: false
    val hasPrev get() = item != null && epIndex > 0

    init {
        scope.launch {
            while (true) {
                delay(500)
                val p = player ?: continue
                if (loading) continue
                pos = p.currentPosition
                dur = p.duration.takeIf { it != C.TIME_UNSET } ?: 0
                buffered = p.bufferedPosition
                if (p.isPlaying && System.currentTimeMillis() - lastSaved > 10_000) savePos()
            }
        }
    }

    /** 放一部片。没指定哪一集：接着上次看的；没看过就从第一集开始。 */
    fun play(it: Api.Item, epKey: String? = null, at: Long? = null) {
        savePos()
        val w = store.watched(it.key)
        val want = epKey ?: w?.epKey?.ifEmpty { null }
        val eps = it.episodes.ifEmpty { item?.takeIf { cur -> cur.key == it.key }?.episodes ?: emptyList() }
        item = it.copy(episodes = eps)
        epIndex = eps.indexOfFirst { e -> e.key == want }.coerceAtLeast(0)
        val resume = at ?: if (w != null && (want == null || w.epKey == want) && !nearEnd(w.pos, w.dur)) w.pos else 0
        open(want ?: ep?.key, resume)
    }

    fun playEpisode(index: Int) {
        val it = item ?: return
        if (index !in it.episodes.indices) return
        savePos()
        epIndex = index
        open(it.episodes[index].key, 0)
    }

    fun next() { if (hasNext) playEpisode(epIndex + 1) }
    fun prev() { if (hasPrev) playEpisode(epIndex - 1) }

    private fun open(epKey: String?, resume: Long, isRetry: Boolean = false) {
        val g = ++gen
        val cur = item ?: return
        if (!isRetry) retried = false
        loading = true; error = null; playing = true
        pos = resume; dur = 0; buffered = 0
        player?.stop()
        fetcher.cancelAll()
        scope.launch {
            try {
                val r = fetcher.resolve(cur.key, epKey, detail = cur.episodes.isEmpty(), urgentReq = true)
                if (g != gen) return@launch
                val info = Hls.parsePlay(r.play)
                if (cur.episodes.isEmpty()) {
                    val full = Api.withDetail(cur, r.detail, r.playlist)
                    item = full
                    epIndex = full.episodes.indexOfFirst { it.key == epKey }.takeIf { it >= 0 }
                        ?: full.episodes.indexOfFirst { it.name == info.quality }.coerceAtLeast(0)
                }
                val pl = withContext(Dispatchers.IO) { Hls.loadPlaylist(info.m3u8) { g != gen } }
                if (g != gen) return@launch
                start(pl, Hls.tokenParams(r.playUrl), resume)
                loading = false
                savePos()
            } catch (e: Exception) {
                if (g != gen) return@launch
                Log.w(TAG, "open failed", e)
                loading = false; playing = false
                error = e.message ?: "播放失败"
            }
        }
    }

    private fun start(pl: Hls.Playlist, token: Map<String, String>, resume: Long) {
        val text = Streams.playlist(pl, store.skipAds).toByteArray()
        val http = OkHttpDataSource.Factory(Api.http).setUserAgent(Api.UA)
            .setDefaultRequestProperties(mapOf("Referer" to "https://www.kubb.tv/", "Origin" to "https://www.kubb.tv"))
        val source = HlsMediaSource.Factory(DataSource.Factory { Streams.Source(text, http.createDataSource(), token) })
            .createMediaSource(MediaItem.Builder().setUri(Streams.URI).setMimeType(MimeTypes.APPLICATION_M3U8).build())
        val p = player ?: create().also { player = it }
        p.setMediaSource(source, resume)
        p.setPlaybackSpeed(speed)
        p.playWhenReady = playing
        p.prepare()
        if (resume > 5000) say("从 ${Hls.fmt(resume / 1000.0)} 接着放")
    }

    private fun create(): ExoPlayer {
        // 边看边放：只在内存里缓冲，不往投影仪的存储里写
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 90_000, 1500, 4000)
            .setTargetBufferBytes(48 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        return ExoPlayer.Builder(ctx).setLoadControl(load)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        buffering = state == Player.STATE_BUFFERING
                        if (state == Player.STATE_READY) retried = false
                        if (state == Player.STATE_ENDED && !loading) onEnded()
                    }

                    override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) {
                        if (!loading) playing = ready
                    }

                    override fun onPlayerError(e: PlaybackException) {
                        Log.w(TAG, "player error", e)
                        val at = currentPosition
                        if (!retried) {                      // 多半是地址过期：重新取一次，从原处接着放
                            retried = true
                            open(ep?.key, at, isRetry = true)
                        } else {
                            playing = false
                            error = "播放中断：${e.cause?.message ?: e.errorCodeName}"
                        }
                    }
                })
            }
    }

    private fun onEnded() {
        pos = dur
        savePos()
        if (store.autoNext && hasNext) { say("接着放下一集"); next() } else stop()
    }

    fun setPlay(on: Boolean) {
        if (error != null) { if (on) retry(); return }
        playing = on
        if (!loading) player?.playWhenReady = on
        if (!on) savePos()
    }

    fun toggle() = setPlay(!playing || error != null)
    fun retry() { if (item != null) open(ep?.key, pos) }

    fun seekTo(ms: Long) {
        val p = player ?: return
        if (loading || dur <= 0) return
        val t = ms.coerceIn(0, (dur - 1000).coerceAtLeast(0))
        pos = t
        p.seekTo(t)
    }

    fun changeSpeed(v: Float) {
        speed = v
        store.speed = v
        player?.setPlaybackSpeed(v)
    }

    /** 关掉播放页，回到原来的页面。 */
    fun stop() {
        savePos()
        gen++
        fetcher.cancelAll()
        player?.release()
        player = null
        item = null
        loading = false; buffering = false; playing = false; error = null
        pos = 0; dur = 0
    }

    private fun nearEnd(p: Long, d: Long) = d > 0 && p > d - 20_000

    fun savePos() {
        val it = item ?: return
        if (loading || dur <= 0) return
        lastSaved = System.currentTimeMillis()
        // 这一集看完了：下次直接从下一集开始
        val done = nearEnd(pos, dur)
        val nextEp = if (done) it.episodes.getOrNull(epIndex + 1) else null
        val e = nextEp ?: ep
        store.remember(Watched(it, e?.key ?: "", if (it.serial) e?.label ?: "" else "", if (done) 0 else pos, if (done) 0 else dur))
        historyTick++
    }

    fun say(s: String) {
        notice = s
        scope.launch { delay(2500); if (notice == s) notice = null }
    }

    var volume: Int
        get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        set(v) = audio.setStreamVolume(AudioManager.STREAM_MUSIC, v.coerceIn(0, maxVolume), 0)
    val maxVolume get() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    // ── 平板来的命令 ──
    fun command(c: JSONObject): JSONObject {
        when (c.optString("cmd")) {
            "play" -> play(Api.itemOf(c.getJSONObject("item")).let { base ->
                val a = c.optJSONArray("eps") ?: JSONArray()
                base.copy(episodes = (0 until a.length()).map { a.getJSONObject(it) }.map { Api.Ep(it.getString("k"), it.getString("n")) })
            }, c.optString("ep").ifEmpty { null }, if (c.has("pos")) c.getLong("pos") else null)
            "episode" -> playEpisode(c.getInt("index"))
            "pause" -> setPlay(false)
            "resume" -> setPlay(true)
            "seek" -> seekTo(c.getLong("ms"))
            "seekBy" -> seekTo(pos + c.getLong("ms"))
            "next" -> next()
            "prev" -> prev()
            "stop" -> stop()
            "speed" -> changeSpeed(c.getDouble("v").toFloat().coerceIn(0.5f, 4f))
            "volume" -> volume = c.getInt("v")
            "forget" -> { store.forget(c.getString("key")); historyTick++ }
        }
        return status(c.optBoolean("history"))
    }

    private fun status(withHistory: Boolean): JSONObject {
        val o = JSONObject().put("version", version).put("fg", foreground)
            .put("vol", volume).put("maxVol", maxVolume).put("speed", speed.toDouble()).put("hist", historyTick)
            .put("verify", fetcher.needVerify.value)
        item?.let {
            o.put("key", it.key).put("title", it.title).put("cover", it.cover).put("epName", epLabel)
                .put("epKey", ep?.key ?: "").put("index", epIndex).put("count", it.episodes.size)
                .put("pos", pos).put("dur", dur).put("playing", playing).put("loading", loading || buffering)
            error?.let { e -> o.put("error", e) }
        }
        if (withHistory) o.put("history", JSONArray(store.history.map { it.toJson() }))
        return o
    }

    companion object { const val TAG = "AyxPlayback" }
}

/** 按「去广告」设置现拼一份播放列表，分片直接从网站的服务器边下边放。 */
@OptIn(UnstableApi::class)
object Streams {
    val URI: Uri = Uri.parse("ayx://local/index.m3u8")

    fun playlist(pl: Hls.Playlist, skipAds: Boolean): String {
        val sel = pl.selected(skipAds, skipAds)
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        sb.append("#EXT-X-TARGETDURATION:${(sel.maxOfOrNull { pl.durations[it] } ?: 10.0).toInt() + 1}\n#EXT-X-MEDIA-SEQUENCE:0\n")
        var prev = -1
        var lastKey: String? = null
        for (i in sel) {
            if (prev >= 0 && (i != prev + 1 || pl.groups[i] != pl.groups[prev])) sb.append("#EXT-X-DISCONTINUITY\n")
            // 密钥对后面所有分片有效；它原来所在的分片可能正好被当广告去掉，所以往前找最近的一个
            val k = (i downTo 0).firstNotNullOfOrNull { pl.keys[it] }
            val line = k?.let { (raw, url) -> if (url == null) raw else raw.replace(Regex("URI=\"[^\"]+\""), "URI=\"$url\"") }
                // 没写 IV 时用的是分片序号；去掉广告后序号会变，所以按原来的序号写明
                ?.let { if ("METHOD=AES" in it && "IV=" !in it) it + ",IV=0x%032x".format(i) else it }
            if (line != null && line != lastKey) { sb.append(line).append('\n'); lastKey = line }
            sb.append("#EXTINF:%.3f,\n".format(java.util.Locale.US, pl.durations[i])).append(pl.segments[i]).append('\n')
            prev = i
        }
        return sb.append("#EXT-X-ENDLIST\n").toString()
    }

    /** 播放列表从内存读；分片和密钥走网络，并补上服务器要的参数。 */
    class Source(private val text: ByteArray, private val net: DataSource, private val token: Map<String, String>) : DataSource {
        private var cur: DataSource? = null

        override fun addTransferListener(l: TransferListener) = net.addTransferListener(l)
        override fun open(spec: DataSpec): Long {
            if (spec.uri.scheme == "ayx") return ByteArrayDataSource(text).also { cur = it }.open(spec)
            cur = net
            return net.open(spec.withUri(Uri.parse(Hls.addParams(spec.uri.toString(), token))))
        }
        override fun read(b: ByteArray, off: Int, len: Int) = cur!!.read(b, off, len)
        override fun getUri(): Uri? = cur?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()
        override fun close() { cur?.close(); cur = null }
    }
}
