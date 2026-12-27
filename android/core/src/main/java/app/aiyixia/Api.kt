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

    /** 大类下面的类型（编号按网站的公开列表归纳）。 */
    val GENRES: Map<String, List<Pair<String, String>>> = mapOf(
        "0,1" to emptyList(),
        "0,1,3" to listOf("喜剧" to "19", "动作" to "21", "爱情" to "20", "科幻" to "23", "剧情" to "28", "悬疑" to "32", "惊悚" to "27",
            "恐怖" to "123", "犯罪" to "22", "奇幻" to "24", "冒险" to "25", "动画" to "113", "战争" to "29", "灾难" to "26", "歌舞" to "30", "网络电影" to "125"),
        "0,1,4" to listOf("爱情" to "146", "古装" to "126", "都市" to "132", "悬疑" to "137", "喜剧" to "133", "剧情" to "152", "家庭" to "130",
            "青春" to "131", "言情" to "127", "偶像" to "129", "奇幻" to "154", "玄幻" to "142", "武侠" to "128", "历史" to "141", "战争" to "134",
            "罪案" to "138", "警匪" to "149", "动作" to "150", "惊悚" to "151", "科幻" to "144", "历险" to "143"),
        "0,1,5" to listOf("真人秀" to "39", "脱口秀" to "43", "选秀" to "38", "竞技" to "91", "晚会" to "92", "情感" to "33", "访谈" to "34", "搞笑" to "40", "网综" to "94", "其它" to "45"),
        "0,1,6" to listOf("热血" to "46", "魔幻" to "53", "冒险" to "121", "爆笑" to "54", "恋爱" to "120", "科幻" to "52", "少女" to "49", "校园" to "119",
            "治愈" to "118", "竞技" to "51", "推理" to "55", "格斗" to "47", "机战" to "48", "灵异" to "56", "穿越" to "116", "泡面" to "117", "其它" to "58"),
    )
    val REGIONS = listOf("大陆", "香港", "台湾", "韩国", "日本", "欧美", "英国", "泰国")
    val YEARS: List<String> get() = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR).let { y -> (y downTo y - 11).map { it.toString() } }

    data class Item(
        val key: String, val title: String, val cover: String = "", val kind: String = "", val genre: String = "",
        val region: String = "", val year: String = "", val lang: String = "", val score: String = "",
        val status: String = "", val update: String = "", val stars: String = "", val director: String = "",
        val desc: String = "", val views: Long = 0, val episodes: List<Ep> = emptyList(),
    ) {
        val sub get() = listOf(year, region, kind.ifEmpty { genre }).filter { it.isNotEmpty() }.joinToString(" · ")
        val serial get() = episodes.size > 1

        /** 不带剧集：平板发给投影仪、投影仪存观看记录用。 */
        fun toJson(): JSONObject = JSONObject().put("key", key).put("title", title).put("cover", cover).put("kind", kind)
            .put("genre", genre).put("region", region).put("year", year).put("lang", lang).put("score", score)
            .put("status", status).put("stars", stars).put("director", director).put("desc", desc.take(600))
    }

    fun itemOf(j: JSONObject) = Item(
        key = j.getString("key"), title = j.s("title"), cover = j.s("cover"), kind = j.s("kind"), genre = j.s("genre"),
        region = j.s("region"), year = j.s("year"), lang = j.s("lang"), score = j.s("score"), status = j.s("status"),
        stars = j.s("stars"), director = j.s("director"), desc = j.s("desc"),
    )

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

    fun browse(cid: String, orderby: Int, page: Int, region: String = "", year: String = ""): Pair<List<Item>, Int> {
        val url = "https://m10.kubb.tv/api/list/Search?cinema=1&page=$page&size=$PAGE&orderby=$orderby&desc=1" +
            "&cid=$cid&isserial=-1&isIndex=-1&isfree=-1&isVertical=-1" +
            (if (region.isEmpty()) "" else "&region=${enc(region)}") + (if (year.isEmpty()) "" else "&year=$year")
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
