package app.aiyixia

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 片源信息：调用爱壹帆网页自己用的公开列表 / 搜索接口。详情、剧集和播放地址需要网页签名，见 [Fetcher]。 */
object Api {
    const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36"
    const val PAGE = 36

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val CATEGORIES = listOf("全部" to "0,1", "电影" to "0,1,3", "电视剧" to "0,1,4", "综艺" to "0,1,5", "动漫" to "0,1,6")
    val SORTS = listOf("最新" to 0, "最热" to 2, "评分" to 3)

    data class Item(
        val key: String, val title: String, val cover: String = "", val kind: String = "", val genre: String = "",
        val region: String = "", val year: String = "", val lang: String = "", val score: String = "",
        val status: String = "", val update: String = "", val stars: String = "", val director: String = "",
        val desc: String = "", val views: Long = 0, val episodes: List<Ep> = emptyList(),
    ) {
        val sub get() = listOf(year, region, kind.ifEmpty { genre }).filter { it.isNotEmpty() }.joinToString(" · ")
        val serial get() = episodes.size > 1
    }

    data class Ep(val key: String, val name: String) {
        val label get() = if (name.matches(Regex("\\d{1,4}"))) "第${name}集" else name
    }

    fun get(url: String): JSONObject {
        val req = Request.Builder().url(url).header("User-Agent", UA).header("Referer", "https://www.kubb.tv/").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            return JSONObject(r.body.string())
        }
    }

    private fun info(j: JSONObject): JSONObject? {
        val d = j.optJSONObject("data") ?: return null
        if (d.optInt("code", 0) != 0) throw RuntimeException(d.optString("msg").ifEmpty { "接口返回错误" })
        val arr = d.optJSONArray("info") ?: return null
        return if (arr.length() > 0) arr.optJSONObject(0) else null
    }

    fun coverUrl(img: String, w: Int = 300, h: Int = 428): String =
        if (img.isEmpty()) "" else img.substringBefore("?") + "?w=$w&h=$h&format=jpg&mode=stretch"

    private fun year(v: String) = Regex("(19|20)\\d\\d").find(v)?.value ?: ""
    private fun score(v: String) = v.trim().let { if (it in setOf("", "暂无评分", "0", "0.0")) "" else it }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun JSONObject.s(k: String) = if (isNull(k)) "" else optString(k, "")

    fun browse(cid: String, orderby: Int, page: Int): Pair<List<Item>, Int> {
        val url = "https://m10.kubb.tv/api/list/Search?cinema=1&page=$page&size=$PAGE&orderby=$orderby&desc=1" +
            "&cid=$cid&isserial=-1&isIndex=-1&isfree=-1&isVertical=-1"
        val i = info(get(url)) ?: return emptyList<Item>() to 0
        val res = i.optJSONArray("result") ?: JSONArray()
        val out = (0 until res.length()).map { res.getJSONObject(it) }.map { r ->
            Item(
                key = r.s("key"), title = r.s("title"), cover = r.s("image"), kind = r.s("atypeName"),
                genre = r.s("cidMapper").ifEmpty { r.s("cid") }.replace(",", " "), region = r.s("regional"),
                year = year(r.s("year")), lang = r.s("lang"), score = score(r.s("score")), status = r.s("lastName"),
                stars = r.s("starring"), director = r.s("directed"), desc = r.s("contxt"),
            )
        }.filter { it.key.isNotEmpty() }
        return out to i.optInt("recordcount")
    }

    /** 搜索接口的字段名对不上：影片 key 放在 contxt 里。 */
    fun search(kw: String, page: Int): Pair<List<Item>, Int> {
        val url = "https://rankv21.kubb.tv/v3/list/briefsearch?tags=${enc(kw)}&orderby=4&page=$page&size=$PAGE&desc=1&isserial=-1&v=1"
        val i = info(get(url)) ?: return emptyList<Item>() to 0
        val res = i.optJSONArray("result") ?: JSONArray()
        val keyRe = Regex("[A-Za-z0-9_-]{6,16}")
        val out = (0 until res.length()).map { res.getJSONObject(it) }.map { r ->
            val k = r.s("contxt")
            Item(
                key = if (keyRe.matches(k)) k else "", title = r.s("title"), cover = r.s("imgPath"),
                kind = r.s("atypeName"), genre = r.s("cid"), region = r.s("regional"), year = year(r.s("postTime")),
                lang = r.s("lang"), score = score(r.s("score")), status = r.s("lastName"),
                stars = r.s("starring"), director = r.s("directed"), desc = r.s("shortDes"),
            )
        }.filter { it.key.isNotEmpty() }
        return out to i.optInt("recordcount")
    }

    fun hot(): List<String> = try {
        val d = get("https://rankv21.kubb.tv/v3/list/gethotsearchlist?cinema=1&size=12&cacheable=1")
            .optJSONObject("data")?.optJSONArray("info") ?: JSONArray()
        val arr = if (d.length() > 0 && d.opt(0) is JSONArray) d.getJSONArray(0) else d
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("title")?.takeIf { t -> t.isNotEmpty() } }
    } catch (e: Exception) {
        emptyList()
    }

    /** 隐藏浏览器拿到的详情 + 剧集列表，补进原来的条目里。 */
    fun withDetail(base: Item, det: JSONObject?, playlist: JSONArray?): Item {
        val eps = if (playlist == null) emptyList() else (0 until playlist.length()).mapNotNull {
            val p = playlist.optJSONObject(it) ?: return@mapNotNull null
            val k = p.s("key")
            if (k.isEmpty()) null else Ep(k, p.s("name").trim())
        }
        if (det == null) return base.copy(episodes = eps)
        fun arr(k: String) = det.optJSONArray(k)?.let { a -> (0 until a.length()).joinToString("、") { a.optString(it) } } ?: ""
        return base.copy(
            title = det.s("title").ifEmpty { base.title },
            cover = base.cover.ifEmpty { det.s("imgPath") },
            kind = det.s("channel").ifEmpty { base.kind },
            genre = det.s("cidMapper").ifEmpty { det.s("videoType") }.replace(",", " ").ifEmpty { base.genre },
            region = det.s("regional").ifEmpty { base.region },
            year = year(det.s("post_Year")).ifEmpty { base.year },
            lang = det.s("language").ifEmpty { base.lang },
            score = score(det.s("score")).ifEmpty { base.score },
            status = det.s("lastName").ifEmpty { base.status },
            update = det.s("updateweekly"),
            stars = arr("stars").ifEmpty { base.stars },
            director = arr("directors").ifEmpty { base.director },
            desc = det.s("contxt").trim().ifEmpty { base.desc },
            views = det.optLong("view"),
            episodes = eps,
        )
    }
}
