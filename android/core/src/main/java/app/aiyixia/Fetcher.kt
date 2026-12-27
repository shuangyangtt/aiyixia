package app.aiyixia

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * 看不见的 WebView：打开播放页，记下网页自己请求到的详情 / 剧集 / 播放数据（这几个接口需要网页签名）。
 * 一次处理一个请求；用户点开详情的请求排在下载任务前面。
 */
class Fetcher(private val ctx: Context) {
    class Resolved(val play: JSONObject?, val playUrl: String, val detail: JSONObject?, val playlist: JSONArray?)

    private class Req(val key: String, val ep: String?, val detail: Boolean) {
        val done = CompletableDeferred<Resolved>()
        var tries = 0
        var t0 = 0L
        var tDet = -1L
        var tVerify = 0L
        var play: JSONObject? = null
        var playUrl = ""
        var det: JSONObject? = null
        var playlist: JSONArray? = null
        var tag = ""
    }

    private val main = Handler(Looper.getMainLooper())
    private val urgent = ArrayDeque<Req>()
    private val queue = ArrayDeque<Req>()
    private var cur: Req? = null
    private var _web: WebView? = null
    private var seq = 0

    val web: WebView get() = _web ?: create().also { _web = it }

    suspend fun resolve(key: String, ep: String?, detail: Boolean = false, urgentReq: Boolean = false): Resolved {
        val r = Req(key, ep, detail)
        withContext(Dispatchers.Main) {
            if (urgentReq) urgent.addLast(r) else queue.addLast(r)
            if (cur == null) next()
        }
        return r.done.await()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(): WebView {
        val w = WebView(ctx.applicationContext)
        w.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true      // 网页里的播放器和广告不要出声
            blockNetworkImage = true
            userAgentString = DESKTOP_UA                 // 用桌面版网页，接口和桌面版一样
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        w.addJavascriptInterface(Bridge(), "AyxBridge")
        val docStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (docStart) WebViewCompat.addDocumentStartJavaScript(w, HOOK_JS, setOf("*"))
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (!docStart) view.evaluateJavascript(HOOK_JS, null)    // 老 WebView：尽早补注入
            }

            // 老 WebView（如投影仪上的 66 版）：onPageStarted 时脚本可能还落在上一个页面里，
            // 所以每次加载资源时再补一次；脚本自己会判断，重复注入没有影响
            override fun onLoadResource(view: WebView, url: String?) {
                if (!docStart) view.evaluateJavascript(HOOK_JS, null)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "hidden WebView renderer gone")
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                _web = null
                cur?.let { r -> cur = null; if (r.tries < 2) retry(r) else finish(r, "内嵌浏览器出错，请重试") }
                onWebRecreated?.invoke()
                return true
            }
        }
        return w
    }

    var onWebRecreated: (() -> Unit)? = null

    /** 网站要求人机验证：界面要把网页显示出来，由用户自己完成。 */
    val needVerify = MutableStateFlow(false)

    private fun verifying(): Boolean {
        val v = VERIFY.containsMatchIn(_web?.title ?: "")
        if (v != needVerify.value) {
            needVerify.value = v
            _web?.settings?.blockNetworkImage = !v
        }
        return v
    }

    /** 用户换了片：还没取到的地址都不要了。只在主线程调用。 */
    fun cancelAll() {
        val old = listOfNotNull(cur) + urgent + queue
        cur = null; urgent.clear(); queue.clear()
        needVerify.value = false
        old.forEach { it.done.completeExceptionally(IOException("已取消")) }
    }

    inner class Bridge {
        @JavascriptInterface
        fun post(s: String) {
            main.post { onMsg(s) }
        }
    }

    private fun next() {
        val r = urgent.removeFirstOrNull() ?: queue.removeFirstOrNull()
        cur = r
        if (r == null) {
            web.loadUrl("about:blank")
            return
        }
        r.t0 = System.currentTimeMillis()
        r.play = null; r.det = null; r.playlist = null; r.tDet = -1
        // 每次加一个不重复的参数：同一页面连续打开时也一定是全新加载，并据此认出消息来自哪次打开
        r.tag = "ayx=${++seq}"
        web.loadUrl("https://www.kubb.tv/play/${r.key}?" + (r.ep?.let { "id=$it&" } ?: "") + r.tag)
        main.postDelayed({ check(r) }, 500)
    }

    private fun check(r: Req) {
        if (cur !== r) return
        if (verifying()) {                               // 等用户自己验证，不计超时（最多等 5 分钟）
            if (r.tVerify == 0L) r.tVerify = System.currentTimeMillis()
            if (System.currentTimeMillis() - r.tVerify < 300_000) {
                r.t0 = System.currentTimeMillis()
                main.postDelayed({ check(r) }, 500)
                return
            }
            needVerify.value = false
            finish(r, "网站要求人机验证，还没有完成")
            return
        }
        val waited = System.currentTimeMillis() - r.t0
        val havePlay = r.play != null
        val ok = havePlay && (!r.detail || (r.det != null && (r.playlist != null || (r.tDet >= 0 && waited > r.tDet + 3000))))
        if (ok || waited > 30_000) {
            if (!ok && !havePlay && r.tries < 2) { retry(r); return }
            finish(r, if (ok || havePlay) null else "获取播放地址超时，请检查网络后重试")
            return
        }
        main.postDelayed({ check(r) }, 500)
    }

    private fun retry(r: Req) {
        r.tries++
        cur = null
        urgent.addFirst(r)
        _web?.loadUrl("about:blank")
        main.postDelayed({ if (cur == null) next() }, 800)
    }

    private fun finish(r: Req, err: String?) {
        if (cur === r) cur = null
        if (err != null) r.done.completeExceptionally(IOException(err))
        else r.done.complete(Resolved(r.play, r.playUrl, r.det, r.playlist))
        main.post { if (cur == null) next() }
    }

    private fun onMsg(s: String) {
        val r = cur ?: return
        try {
            val m = JSONObject(s)
            val page = m.optString("page")
            // 只认这一次打开的页面发出的消息（上一集页面迟到的消息不能算进来）
            if (!page.contains(r.key) || !page.contains(r.tag)) return
            val body = m.optString("body").let { if (it.isEmpty() || it == "null") null else JSONObject(it) } ?: return
            val info = body.optJSONObject("data")?.optJSONArray("info")
            when (m.optString("kind")) {
                "play" -> if (r.play == null) { r.play = body; r.playUrl = m.optString("url") }
                "detail" -> if (r.det == null && info != null && info.length() > 0) {
                    r.det = info.getJSONObject(0); r.tDet = System.currentTimeMillis() - r.t0
                }
                "playlist" -> if (r.playlist == null && info != null && info.length() > 0) {
                    r.playlist = info.getJSONObject(0).optJSONArray("playList") ?: JSONArray()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "bad message", e)
        }
    }

    companion object {
        const val TAG = "AyxFetcher"
        private val VERIFY = Regex("Just a moment|Attention Required|请稍候|正在进行安全验证", RegexOption.IGNORE_CASE)
        const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        val HOOK_JS = """
(function () {
  if (window.__aiyixia) return; window.__aiyixia = 1;
  const post = o => { try { window.AyxBridge.post(JSON.stringify(o)); } catch (e) {} };
  const abs = u => { try { return new URL(String(u), location.href).href; } catch (e) { return String(u); } };
  const kind = u => /\/v3\/video\/play(\?|$)/.test(u) ? 'play' : /\/v3\/video\/detail(\?|$)/.test(u) ? 'detail'
                  : /\/v3\/video\/languagesplaylist(\?|$)/.test(u) ? 'playlist' : '';
  const send = (u, b) => post({kind: kind(u), url: u, body: b, page: location.href});
  const oOpen = XMLHttpRequest.prototype.open, oSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (m, u) { this.__ayx = abs(u); return oOpen.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function () {
    if (kind(this.__ayx || '')) {
      const x = this;
      x.addEventListener('load', () => {
        let b = null;
        try { b = (x.responseType === '' || x.responseType === 'text') ? x.responseText : JSON.stringify(x.response); } catch (e) {}
        send(x.__ayx, b);
      });
    }
    return oSend.apply(this, arguments);
  };
  const oFetch = window.fetch;
  window.fetch = function (i, init) {
    const u = abs(typeof i === 'string' ? i : (i && i.url) || '');
    const p = oFetch.apply(this, arguments);
    if (kind(u)) p.then(r => r.clone().text()).then(b => send(u, b)).catch(() => {});
    return p;
  };
})();
""".trimIndent()
    }
}
