package app.aiyixia

import android.net.Uri
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/** 播放数据解析、m3u8 解析和广告识别（与桌面版 hlsdl.py 同一套规则）。 */
object Hls {
    class PlayInfo(val m3u8: String, val preroll: List<String>, val quality: String)

    /** /v3/video/play 的返回：isHls 的那条是正片，其余带时长的 mp4 是片头贴片广告。 */
    fun parsePlay(j: JSONObject?): PlayInfo {
        val data = j?.optJSONObject("data") ?: throw IOException("没有播放数据")
        val info = data.optJSONArray("info")
        if (info == null || info.length() == 0) throw IOException(data.optString("msg").ifEmpty { "没有返回视频信息（可能需要 VIP 或已下架）" })
        val i0 = info.getJSONObject(0)
        val paths = i0.optJSONArray("flvPathList") ?: throw IOException("没有找到正片地址")
        var main: String? = null
        val pre = mutableListOf<String>()
        for (k in 0 until paths.length()) {
            val p = paths.getJSONObject(k)
            val r = p.optString("result")
            if (r.isEmpty()) continue
            if (p.optBoolean("isHls")) main = r else if (p.optDouble("duration", 0.0) > 0) pre += r
        }
        return PlayInfo(main ?: throw IOException("没有找到正片地址（可能是 VIP 专享）"), pre, i0.optString("mediaTitle"))
    }

    /** CDN 要求分片地址带 vv / pub（取自播放接口地址），否则直接断开连接。 */
    fun tokenParams(url: String): Map<String, String> {
        val u = Uri.parse(url)
        return listOf("vv", "pub").mapNotNull { k -> u.getQueryParameter(k)?.let { k to it } }.toMap()
    }

    fun addParams(url: String, extra: Map<String, String>): String {
        if (extra.isEmpty()) return url
        val u = Uri.parse(url)
        val add = extra.filterKeys { u.getQueryParameter(it) == null }
        if (add.isEmpty()) return url
        val b = u.buildUpon()
        add.forEach { (k, v) -> b.appendQueryParameter(k, v) }
        return b.build().toString()
    }

    class Cancelled : IOException("已取消")

    /** 下载一个地址；cancel() 返回 true 时尽快停下。失败自动重试。 */
    fun fetch(url: String, cancel: () -> Boolean = { false }, tries: Int = 5): ByteArray {
        var last: Exception? = null
        repeat(tries) { attempt ->
            if (cancel()) throw Cancelled()
            try {
                val req = Request.Builder().url(url).header("User-Agent", Api.UA)
                    .header("Referer", "https://www.kubb.tv/").header("Origin", "https://www.kubb.tv").build()
                Api.http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    val src = r.body.byteStream()
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(65536)
                    while (true) {
                        if (cancel()) throw Cancelled()
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    return out.toByteArray()
                }
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                last = e
                val wait = minOf(1000L + attempt * 2000L, 8000L)
                var waited = 0L
                while (waited < wait) {
                    if (cancel()) throw Cancelled()
                    Thread.sleep(200); waited += 200
                }
            }
        }
        throw last ?: IOException("下载失败")
    }

    class Playlist(val url: String) {
        val segments = mutableListOf<String>()
        val durations = mutableListOf<Double>()
        val groups = mutableListOf<Int>()            // 被 EXT-X-DISCONTINUITY 隔开的第几段
        val keys = mutableMapOf<Int, Pair<String, String?>>()   // 分片序号 → (EXT-X-KEY 原文, key 地址)
        val ads = mutableListOf<Triple<Int, Int, String>>()   // (起, 止(不含), start|mid|end)
        val duration get() = durations.sum()

        fun selected(skipStart: Boolean, skipMid: Boolean): List<Int> {
            val drop = HashSet<Int>()
            for ((a, b, pos) in ads) if ((pos == "start" && skipStart) || (pos != "start" && skipMid)) drop.addAll(a until b)
            return segments.indices.filter { it !in drop }
        }
    }

    private fun dirOf(u: String) = Uri.parse(u).let { (it.host ?: "") + (it.path ?: "").substringBeforeLast("/") }
    private fun namePattern(u: String) = (Uri.parse(u).lastPathSegment ?: "").replace(Regex("\\d+"), "#")

    /** 片中插播广告：被分段标记隔开的一小段（< 3 分钟），且分片目录或文件名规律跟正片不同。 */
    fun detectAds(pl: Playlist) {
        val n = pl.segments.size
        if (n == 0) return
        val durByDir = HashMap<String, Double>()
        pl.segments.forEachIndexed { i, u -> durByDir.merge(dirOf(u), pl.durations[i], Double::plus) }
        val mainDir = durByDir.maxBy { it.value }.key
        val pat = pl.segments.groupingBy { namePattern(it) }.eachCount().maxBy { it.value }.key
        val runs = mutableListOf<Pair<Int, Int>>()
        var start = 0
        for (i in 1..n) if (i == n || pl.groups[i] != pl.groups[start]) { runs += start to i; start = i }
        for ((a, b) in runs) {
            val seg = pl.segments.subList(a, b)
            val dur = pl.durations.subList(a, b).sum()
            val foreign = seg.all { dirOf(it) != mainDir } || seg.all { namePattern(it) != pat }
            if (foreign && dur < 180 && (runs.size > 1 || b - a < n)) {
                pl.ads += Triple(a, b, if (a == 0) "start" else if (b == n) "end" else "mid")
            }
        }
    }

    fun loadPlaylist(url: String, cancel: () -> Boolean = { false }): Playlist {
        val text = String(fetch(url, cancel), Charsets.UTF_8)
        val lines = text.lines()
        if (text.contains("#EXT-X-STREAM-INF")) {          // 主列表：挑码率最高的
            var best: String? = null
            var bestBw = -1L
            lines.forEachIndexed { i, ln ->
                if (ln.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("BANDWIDTH=(\\d+)").find(ln)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    val nxt = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    if (nxt != null && bw > bestBw) { best = resolve(url, nxt.trim()); bestBw = bw }
                }
            }
            return loadPlaylist(best ?: throw IOException("主播放列表里没有可用的清晰度"), cancel)
        }
        val pl = Playlist(url)
        var cur = 0.0
        var grp = 0
        var pendingKey: Pair<String, String?>? = null
        for (raw in lines) {
            val ln = raw.trim()
            when {
                ln.startsWith("#EXTINF:") -> cur = ln.substring(8).substringBefore(",").toDoubleOrNull() ?: 0.0
                ln.startsWith("#EXT-X-DISCONTINUITY") -> grp++
                ln.startsWith("#EXT-X-KEY") -> {
                    val m = Regex("URI=\"([^\"]+)\"").find(ln)
                    pendingKey = ln to m?.groupValues?.get(1)?.let { resolve(url, it) }
                }
                ln.isNotEmpty() && !ln.startsWith("#") -> {
                    pendingKey?.let { pl.keys[pl.segments.size] = it; pendingKey = null }
                    pl.segments += resolve(url, ln); pl.durations += cur; pl.groups += grp
                }
            }
        }
        if (pl.segments.isEmpty()) throw IOException("播放列表是空的")
        detectAds(pl)
        return pl
    }

    fun resolve(base: String, ref: String): String = java.net.URI(base).resolve(ref.replace(" ", "%20")).toString()

    fun fmt(sec: Double): String {
        val s = maxOf(0, Math.round(sec).toInt())
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
    }

    fun size(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "${b / 1024} KB"
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }
}
