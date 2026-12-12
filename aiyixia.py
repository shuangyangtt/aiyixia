#!/usr/bin/python3
"""爱壹夏 —— 爱壹帆（kubb.tv）的纯净客户端：只看封面和信息，选好就下载，用自带播放器看（支持边下边播）。

- 发现：搜索 / 分类 / 排序，调用网页自己用的公开列表接口
- 详情、剧集、播放地址：需要网页签名，由一个看不见的内嵌浏览器打开播放页，记下它请求到的数据
- 下载：分片并行下载、去广告、可暂停续传，ffmpeg 合并成 MP4
- 播放：GStreamer；下载中的视频由本机小服务器包装成 HLS，播放器要哪段就优先下哪段
"""
import hashlib
import json
import os
import re
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor

os.environ.setdefault("WEBKIT_DISABLE_DMABUF_RENDERER", "1")   # AMD 显卡 + WebKit DMABUF 会崩溃
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import gi  # noqa: E402

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
gi.require_version("WebKit", "6.0")
gi.require_version("GdkPixbuf", "2.0")
from gi.repository import Adw, Gdk, GdkPixbuf, Gio, GLib, GObject, Gtk, WebKit  # noqa: E402

import hlsdl  # noqa: E402
import kubb  # noqa: E402
import player  # noqa: E402
from streamsrv import StreamServer  # noqa: E402

VERSION = "3.2"
APP_ID = "local.AiYiXia"
_home = os.environ.get("AYX_HOME")
DATA = os.path.join(_home, "data") if _home else os.path.expanduser("~/.local/share/aiyixia")
CACHE = os.path.join(_home, "cache") if _home else os.path.expanduser("~/.cache/aiyixia")
CONF = os.path.join(_home, "settings.json") if _home else os.path.expanduser("~/.config/aiyixia/settings.json")
DEFAULT_OUT = os.path.join(_home, "videos") if _home else os.path.join(
    GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_VIDEOS) or os.path.expanduser("~/Videos"), "爱壹夏")
SELFTEST = os.environ.get("AYX_SELFTEST")          # 截图保存目录


def dbg(*a):
    if os.environ.get("AYX_DEBUG"):
        print("[dbg]", *a, flush=True)

DEFAULTS = dict(skip_start=True, skip_mid=True, concurrent=2, threads=8, out_dir="", series_folder=True,
                remember_pos=True, auto_next=True, notify=True, resume_on_start=True, volume=0.8, speed=1.0)

HOOK_JS = r"""
(function () {
  if (window.__aiyixia) return; window.__aiyixia = 1;
  const post = o => { try { window.webkit.messageHandlers.aiyixia.postMessage(JSON.stringify(o)); } catch (e) {} };
  const abs = u => { try { return new URL(String(u), location.href).href; } catch (e) { return String(u); } };
  const kind = u => /\/v3\/video\/play(\?|$)/.test(u) ? 'play' : /\/v3\/video\/detail(\?|$)/.test(u) ? 'detail'
                  : /\/v3\/video\/languagesplaylist(\?|$)/.test(u) ? 'playlist' : '';
  const send = (u, b) => post({t: 'api', kind: kind(u), url: u, body: b, page: location.href});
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
"""

CSS = """
.cover { border-radius: 10px; background: alpha(currentColor, .08); }
.card-btn { padding: 6px; border-radius: 14px; }
.card-title { font-weight: 700; }
.badge { background: rgba(0,0,0,.66); color: white; border-radius: 6px; padding: 1px 6px; font-size: 9pt; margin: 6px; }
.score { background: #e5a50a; color: #241f31; border-radius: 6px; padding: 1px 6px; font-size: 9pt; font-weight: 700; margin: 6px; }
.dim { opacity: .65; }
.ep-btn { min-width: 58px; }
.ep-done { color: @success_color; }
.meta-key { opacity: .6; }
.big-title { font-size: 22pt; font-weight: 800; }
.mask { background: @window_bg_color; }
"""


# ───────────────────────────── 存储 ─────────────────────────────
def _load(path, default):
    try:
        with open(path) as f:
            return json.load(f)
    except Exception:  # noqa: BLE001
        return default


def _save(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)
    os.replace(tmp, path)


class Store:
    def __init__(self):
        self.settings = dict(DEFAULTS, **_load(CONF, {}))
        self.positions = _load(os.path.join(DATA, "positions.json"), {})
        self.library = _load(os.path.join(DATA, "library.json"), {})     # 文件路径 → 信息
        self._pos_dirty = 0

    @property
    def out_dir(self):
        return self.settings.get("out_dir") or DEFAULT_OUT

    def save_settings(self):
        _save(CONF, self.settings)

    def get_pos(self, key):
        return float(self.positions.get(key, 0))

    def set_pos(self, key, sec):
        if sec <= 0:
            self.positions.pop(key, None)
        else:
            self.positions[key] = round(sec, 1)
        _save(os.path.join(DATA, "positions.json"), self.positions)

    def save_library(self):
        _save(os.path.join(DATA, "library.json"), self.library)


# ───────────────────────────── 封面 ─────────────────────────────
class SizedPaintable(GObject.Object, Gdk.Paintable):
    """高分屏上用 2 倍像素的图，但按逻辑大小显示（Gtk.Picture 默认按像素大小算尺寸）。"""

    def __init__(self, tex, w, h):
        super().__init__()
        self.tex, self.w, self.h = tex, w, h

    def do_get_intrinsic_width(self):
        return self.w

    def do_get_intrinsic_height(self):
        return self.h

    def do_snapshot(self, snapshot, width, height):
        self.tex.snapshot(snapshot, width, height)

    def do_get_flags(self):
        return Gdk.PaintableFlags.SIZE | Gdk.PaintableFlags.CONTENTS


class Covers:
    def __init__(self):
        self.dir = os.path.join(CACHE, "covers")
        os.makedirs(self.dir, exist_ok=True)
        self.pool = ThreadPoolExecutor(6)
        self.mem = {}

    def path_for(self, url):
        return os.path.join(self.dir, hashlib.md5(url.encode()).hexdigest() + ".jpg")

    def load(self, url, picture):
        """异步把封面放进 Gtk.Picture（按图片框大小裁剪缩放，保证每张卡片一样大）。"""
        if not url:
            return
        w, h = picture._box
        url = kubb.cover_url(url, 300, 428)
        mk = (url, w, h)
        picture._want = mk
        if mk in self.mem:
            picture.set_paintable(self.mem[mk])
            return
        p = self.path_for(url)
        sc = max(1, picture.get_scale_factor())

        def work():
            if not os.path.exists(p):
                try:
                    data = hlsdl.http_get(url, timeout=15, tries=2)
                    with open(p + ".part", "wb") as f:
                        f.write(data)
                    os.replace(p + ".part", p)
                except Exception:  # noqa: BLE001
                    return
            try:
                pb = GdkPixbuf.Pixbuf.new_from_file(p)
                tw, th = w * sc, h * sc
                k = max(tw / pb.get_width(), th / pb.get_height())
                sw, sh = max(tw, round(pb.get_width() * k)), max(th, round(pb.get_height() * k))
                pb = pb.scale_simple(sw, sh, GdkPixbuf.InterpType.BILINEAR)
                pb = pb.new_subpixbuf((sw - tw) // 2, (sh - th) // 2, tw, th).copy()
            except Exception:  # noqa: BLE001
                return
            GLib.idle_add(self._set, mk, pb, picture)
        self.pool.submit(work)

    def _set(self, mk, pb, picture):
        tex = self.mem.get(mk) or SizedPaintable(Gdk.Texture.new_for_pixbuf(pb), mk[1], mk[2])
        if len(self.mem) > 800:
            self.mem.clear()
        self.mem[mk] = tex
        if getattr(picture, "_want", None) == mk:
            picture.set_paintable(tex)
        return False


# ───────────────────────────── 隐藏浏览器 ─────────────────────────────
class Fetcher:
    """看不见的 WebView：打开播放页，记下网页自己请求到的详情 / 剧集 / 播放数据。一次处理一个请求。"""

    def __init__(self):
        sess = WebKit.NetworkSession.new(os.path.join(DATA, "web"), os.path.join(CACHE, "web"))
        sess.get_cookie_manager().set_persistent_storage(os.path.join(DATA, "cookies.sqlite"),
                                                         WebKit.CookiePersistentStorage.SQLITE)
        ucm = WebKit.UserContentManager()
        ucm.add_script(WebKit.UserScript.new(HOOK_JS, WebKit.UserContentInjectedFrames.ALL_FRAMES,
                                             WebKit.UserScriptInjectionTime.START, None, None))
        ucm.register_script_message_handler("aiyixia", None)
        ucm.connect("script-message-received::aiyixia", self._on_msg)
        self.sess, self.ucm = sess, ucm
        self.holder = None            # 主窗口里垫在最底下的容器
        self.view = self._make_view()
        self.urgent, self.queue = [], []
        self.cur = None
        self.timer = 0

    def _make_view(self):
        view = WebKit.WebView(network_session=self.sess, user_content_manager=self.ucm, hexpand=True, vexpand=True)
        st = view.get_settings()
        st.set_hardware_acceleration_policy(WebKit.HardwareAccelerationPolicy.NEVER)
        st.set_javascript_can_open_windows_automatically(False)
        st.set_auto_load_images(False)
        view.set_is_muted(True)
        view.connect("create", lambda *a: None)
        view.connect("web-process-terminated", self._on_crash)
        view.connect("script-dialog", self._on_dialog)
        if os.environ.get("AYX_DEBUG"):
            view.connect("load-changed", lambda v, e: dbg("load", e.value_nick, (v.get_uri() or "")[-40:]))
        return view

    def _on_dialog(self, view, dialog):
        # 网页弹出的 alert / confirm 在看不见的浏览器里没人能关，会卡住之后的加载：直接替用户关掉
        dbg("script dialog dismissed:", dialog.get_message()[:60])
        if dialog.get_dialog_type() == WebKit.ScriptDialogType.CONFIRM:
            dialog.confirm_set_confirmed(False)
        return True        # 同步处理完：不要自己调 dialog.close()，WebKit 会释放它（自己关会重复释放导致崩溃）

    def _rebuild(self):
        """换一个全新的 WebView（重试仍失败时的兜底）。"""
        dbg("rebuild hidden web view")
        old = self.view
        self.view = self._make_view()
        if self.holder is not None:
            self.holder.remove(old)
            self.holder.append(self.view)
        old.try_close()

    def resolve(self, key, ep_key, cb, detail=False, urgent=False):
        """cb(result 或 None, 错误文字)。result = dict(play, play_url, detail, playlist)。"""
        (self.urgent if urgent else self.queue).append(dict(key=key, ep=ep_key, cb=cb, detail=detail))
        if not self.cur:
            self._next()

    def cancel_for(self, cb_owner):
        self.queue = [r for r in self.queue if getattr(r["cb"], "__self__", None) is not cb_owner]

    def _next(self):
        if self.cur:                 # 已经有请求在进行（重复调度时直接忽略，避免把它冲掉）
            return False
        q = self.urgent or self.queue
        if not q:
            self.cur = None
            self.view.load_uri("about:blank")
            return False
        r = q.pop(0)
        r.setdefault("tries", 0)
        r.update(play=None, play_url="", det=None, playlist=None, t0=time.time(), done=False)
        self.cur = r
        # 每次加一个不重复的参数：同一页面连续打开时也一定是全新加载，并据此认出消息来自哪次打开
        self.seq = getattr(self, "seq", 0) + 1
        r["tag"] = f"ayx={self.seq}"
        url = f"https://www.kubb.tv/play/{r['key']}?" + (f"id={r['ep']}&" if r["ep"] else "") + r["tag"]
        dbg("fetch start", r["ep"], "try", r["tries"], "queued", len(self.urgent), len(self.queue))
        self.view.load_uri(url)
        if self.timer:
            GLib.source_remove(self.timer)
        self.timer = GLib.timeout_add(500, self._check)
        return False

    def _check(self):
        r = self.cur
        if not r:
            self.timer = 0
            return False
        waited = time.time() - r["t0"]
        have_play = r["play"] is not None
        ok = have_play and (not r["detail"] or (r["det"] is not None and (r["playlist"] is not None or
                                                                         waited > r.get("t_det", waited) + 3)))
        if ok or waited > 30:
            self.timer = 0
            if not ok and not have_play and r["tries"] < 2:      # 网页偶尔卡住：换个空白页再试
                self._retry(r)
                return False
            self._finish(None if ok else ("获取播放地址超时，请检查网络后重试" if not have_play else None))
            return False
        return True

    def _retry(self, r):
        r["tries"] += 1
        self.cur = None
        self.urgent.insert(0, r)
        if r["tries"] >= 2:
            self._rebuild()
        self.view.load_uri("about:blank")
        GLib.timeout_add(800, self._next)

    def _on_crash(self, view, reason):
        print("hidden web process terminated:", reason, flush=True)
        r = self.cur
        if r and not r["done"]:
            if self.timer:
                GLib.source_remove(self.timer)
                self.timer = 0
            if r["tries"] < 2:
                self._retry(r)
            else:
                self._finish("内嵌浏览器出错，请重试")

    def _finish(self, err):
        r, self.cur = self.cur, None
        dbg("fetch finish", r and r["ep"], err)
        if r["done"]:
            return
        r["done"] = True
        res = None if err else dict(play=r["play"], play_url=r["play_url"], detail=r["det"],
                                    playlist=r["playlist"])
        try:
            r["cb"](res, err)
        except Exception as e:  # noqa: BLE001
            print("fetch callback error:", e, flush=True)
        GLib.idle_add(self._next)

    def _on_msg(self, ucm, val):
        r = self.cur
        if not r:
            return
        try:
            m = json.loads(val.to_string())
            body = json.loads(m.get("body") or "null")
        except Exception:  # noqa: BLE001
            return
        dbg("fetch msg", m.get("kind"), (m.get("page") or "")[-30:], "cur ep", r["ep"])
        page = m.get("page") or ""
        # 只认这一次打开的页面发出的消息（上一集页面迟到的消息不能算进来）
        if r["key"] not in page or r["tag"] not in page:
            return
        info = ((body or {}).get("data") or {}).get("info") or []
        if m["kind"] == "play" and r["play"] is None:
            r["play"], r["play_url"] = body, m["url"]
        elif m["kind"] == "detail" and r["det"] is None and info:
            r["det"] = info[0]
            r["t_det"] = time.time() - r["t0"]
        elif m["kind"] == "playlist" and r["playlist"] is None and info:
            r["playlist"] = info[0].get("playList") or []


# ───────────────────────────── 小组件 ─────────────────────────────
def cover_picture(w, h):
    pic = Gtk.Picture(content_fit=Gtk.ContentFit.COVER, can_shrink=True, css_classes=["cover"],
                      overflow=Gtk.Overflow.HIDDEN, halign=Gtk.Align.START, valign=Gtk.Align.START,
                      hexpand=False, vexpand=False)
    pic.set_size_request(w, h)
    pic._box = (w, h)
    return pic


def sub_line(it):
    return " · ".join(x for x in (it.get("year"), it.get("region"), it.get("kind") or it.get("genre")) if x)


def ep_label(name):
    return f"第{name}集" if re.fullmatch(r"\d{1,4}", name or "") else (name or "")


def card(it, covers, on_click, w=150, h=214):
    btn = Gtk.Button(css_classes=["flat", "card-btn"], tooltip_text=it.get("title", ""),
                     halign=Gtk.Align.CENTER, valign=Gtk.Align.START)
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, width_request=w)
    ov = Gtk.Overlay()
    pic = cover_picture(w, h)
    covers.load(it.get("cover"), pic)
    ov.set_child(pic)
    if it.get("status"):
        ov.add_overlay(Gtk.Label(label=it["status"][:12], css_classes=["badge"], halign=Gtk.Align.START,
                                 valign=Gtk.Align.END))
    if it.get("score"):
        ov.add_overlay(Gtk.Label(label=it["score"], css_classes=["score"], halign=Gtk.Align.END,
                                 valign=Gtk.Align.START))
    box.append(ov)
    box.append(Gtk.Label(label=it.get("title", ""), xalign=0, ellipsize=3, max_width_chars=12,
                         css_classes=["card-title"]))
    box.append(Gtk.Label(label=sub_line(it), xalign=0, ellipsize=3, max_width_chars=14,
                         css_classes=["caption", "dim"]))
    btn.set_child(box)
    btn.connect("clicked", lambda *_: on_click(it))
    return btn


def flowbox():
    return Gtk.FlowBox(selection_mode=Gtk.SelectionMode.NONE, homogeneous=True, valign=Gtk.Align.START,
                       halign=Gtk.Align.CENTER,
                       max_children_per_line=40, min_children_per_line=2, column_spacing=4, row_spacing=8,
                       margin_start=12, margin_end=12, margin_top=6, margin_bottom=18)


# ───────────────────────────── 发现页 ─────────────────────────────
class DiscoverPage(Gtk.Box):
    def __init__(self, win):
        super().__init__(orientation=Gtk.Orientation.VERTICAL)
        self.win = win
        self.mode = "browse"
        self.keyword = ""
        self.cid, self.orderby = kubb.CATEGORIES[0][1], kubb.SORTS[0][1]
        self.page, self.total, self.loading, self.gen = 0, 0, False, 0

        bar = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin_top=12, margin_start=18,
                      margin_end=18, margin_bottom=6)
        self.entry = Gtk.SearchEntry(placeholder_text="搜索影片、剧集、综艺、动漫…", hexpand=True)
        self.entry.connect("activate", lambda e: self.do_search(e.get_text().strip()))
        self.entry.connect("stop-search", lambda e: (e.set_text(""), self.do_search("")))
        bar.append(Adw.Clamp(maximum_size=720, child=self.entry))
        row = Gtk.Box(spacing=8, halign=Gtk.Align.CENTER)
        self.cat_box = Gtk.Box(css_classes=["linked"])
        first = None
        for name, cid in kubb.CATEGORIES:
            b = Gtk.ToggleButton(label=name, group=first)
            first = first or b
            b.connect("toggled", self.on_cat, cid)
            self.cat_box.append(b)
        first.set_active(True)
        row.append(self.cat_box)
        self.sort = Gtk.DropDown.new_from_strings([s for s, _ in kubb.SORTS])
        self.sort.connect("notify::selected", self.on_sort)
        row.append(self.sort)
        bar.append(row)
        self.hot_row = Gtk.Box(spacing=4, halign=Gtk.Align.CENTER, visible=False)
        self.hot_row.append(Gtk.Label(label="热搜", css_classes=["dim", "caption"], margin_end=4))
        self.hot = Gtk.Box(spacing=2)
        self.hot_row.append(self.hot)
        bar.append(self.hot_row)
        self.result_lbl = Gtk.Label(css_classes=["dim", "caption"], visible=False)
        bar.append(self.result_lbl)
        self.append(bar)

        self.grid = flowbox()
        self.more = Gtk.Box(halign=Gtk.Align.CENTER, margin_bottom=24)
        self.more_spin = Gtk.Spinner(spinning=True, visible=False)
        self.more_btn = Gtk.Button(label="加载更多", css_classes=["pill"], visible=False)
        self.more_btn.connect("clicked", lambda *_: self.load_page())
        self.more.append(self.more_spin)
        self.more.append(self.more_btn)
        inner = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        inner.append(self.grid)
        inner.append(self.more)
        self.status = Adw.StatusPage(visible=False, vexpand=True)
        inner.append(self.status)
        self.sc = Gtk.ScrolledWindow(vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER, child=inner)
        self.sc.connect("edge-reached", lambda s, pos: pos == Gtk.PositionType.BOTTOM and self.load_page())
        self.append(self.sc)
        self.reload()
        threading.Thread(target=self._load_hot, daemon=True).start()

    def _load_hot(self):
        words = kubb.hot_keywords(10)
        GLib.idle_add(self._show_hot, words)

    def _show_hot(self, words):
        for w in words:
            b = Gtk.Button(label=w, css_classes=["flat"])
            b.connect("clicked", lambda _b, w=w: (self.entry.set_text(w), self.do_search(w)))
            self.hot.append(b)
        self.hot_row.set_visible(bool(words) and self.mode == "browse")
        return False

    def on_cat(self, btn, cid):
        if btn.get_active() and cid != self.cid:
            self.cid = cid
            if self.mode == "search":
                self.entry.set_text("")
                self.mode = "browse"
            self.reload()

    def on_sort(self, dd, _p):
        self.orderby = kubb.SORTS[dd.get_selected()][1]
        if self.mode == "browse":
            self.reload()

    def do_search(self, kw):
        self.keyword = kw
        self.mode = "search" if kw else "browse"
        self.reload()

    def reload(self):
        self.gen += 1
        self.page, self.total, self.loading = 0, 0, False
        child = self.grid.get_first_child()
        while child:
            nxt = child.get_next_sibling()
            self.grid.remove(child)
            child = nxt
        self.status.set_visible(False)
        self.hot_row.set_visible(self.mode == "browse" and self.hot.get_first_child() is not None)
        self.cat_box.set_sensitive(True)
        self.sort.set_sensitive(self.mode == "browse")
        self.sc.get_vadjustment().set_value(0)
        self.load_page()

    def load_page(self):
        if self.loading or (self.page and self.page * kubb.PAGE_SIZE >= self.total):
            return
        self.loading = True
        self.more_btn.set_visible(False)
        self.more_spin.set_visible(True)
        gen, page, mode, kw, cid, ob = self.gen, self.page + 1, self.mode, self.keyword, self.cid, self.orderby

        def work():
            try:
                items, total = kubb.search(kw, page) if mode == "search" else kubb.browse(cid, ob, page)
                err = None
            except Exception as e:  # noqa: BLE001
                items, total, err = [], 0, str(e)
            GLib.idle_add(self._show, gen, page, items, total, err)
        threading.Thread(target=work, daemon=True).start()

    def _show(self, gen, page, items, total, err):
        if gen != self.gen:
            return False
        self.loading = False
        self.more_spin.set_visible(False)
        if err and page == 1:
            self.status.set_icon_name("network-error-symbolic")
            self.status.set_title("加载失败")
            self.status.set_description(err)
            self.status.set_visible(True)
            return False
        self.page, self.total = page, total
        for it in items:
            self.grid.append(card(it, self.win.covers, self.win.open_detail))
        if self.mode == "search":
            self.result_lbl.set_label(f"「{self.keyword}」共找到 {total} 个结果")
        self.result_lbl.set_visible(self.mode == "search")
        if page == 1 and not items:
            self.status.set_icon_name("system-search-symbolic")
            self.status.set_title("没有找到")
            self.status.set_description("换个关键词试试，比如片名里的两三个字")
            self.status.set_visible(True)
        self.more_btn.set_visible(self.page * kubb.PAGE_SIZE < self.total)
        if SELFTEST:
            self.win.selftest_event("discover", page)
        return False


# ───────────────────────────── 详情页 ─────────────────────────────
class DetailPage(Adw.NavigationPage):
    def __init__(self, win, it):
        super().__init__(title=it.get("title") or "详情")
        self.win, self.it = win, dict(it)
        self.episodes = []
        self.ep_btns = []

        outer = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18, margin_top=18, margin_bottom=30,
                        margin_start=24, margin_end=24)
        top = Gtk.Box(spacing=24)
        self.pic = cover_picture(220, 314)
        self.pic.set_valign(Gtk.Align.START)
        win.covers.load(it.get("cover"), self.pic)
        top.append(self.pic)
        info = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, hexpand=True, valign=Gtk.Align.START)
        self.lbl_title = Gtk.Label(xalign=0, wrap=True, css_classes=["big-title"])
        info.append(self.lbl_title)
        self.lbl_meta = Gtk.Label(xalign=0, wrap=True, css_classes=["dim"])
        info.append(self.lbl_meta)
        self.grid = Gtk.Grid(column_spacing=12, row_spacing=6, margin_top=6)
        info.append(self.grid)
        self.lbl_desc = Gtk.Label(xalign=0, wrap=True, margin_top=6, width_chars=30, max_width_chars=60)
        info.append(self.lbl_desc)
        self.actions = Gtk.Box(spacing=8, margin_top=10)
        self.loading = Gtk.Box(spacing=8)
        self.loading.append(Gtk.Spinner(spinning=True))
        self.loading.append(Gtk.Label(label="正在获取详情和剧集…", css_classes=["dim"]))
        self.actions.append(self.loading)
        info.append(self.actions)
        top.append(info)
        outer.append(top)

        self.ep_head = Gtk.Box(spacing=8, visible=False)
        self.ep_title = Gtk.Label(xalign=0, hexpand=True, css_classes=["title-4"])
        self.ep_head.append(self.ep_title)
        for label, cb in (("全选", lambda *_: self.select(True)), ("清空", lambda *_: self.select(False)),
                          ("选未下载的", lambda *_: self.select_new())):
            b = Gtk.Button(label=label, css_classes=["flat"])
            b.connect("clicked", cb)
            self.ep_head.append(b)
        outer.append(self.ep_head)
        self.ep_box = Gtk.FlowBox(selection_mode=Gtk.SelectionMode.NONE, max_children_per_line=30,
                                  column_spacing=6, row_spacing=6, homogeneous=True, visible=False)
        outer.append(self.ep_box)

        sc = Gtk.ScrolledWindow(hscrollbar_policy=Gtk.PolicyType.NEVER,
                                child=Adw.Clamp(maximum_size=1100, child=outer))
        self.set_child(sc)
        self.render_info()
        win.fetcher.resolve(it["key"], None, self.on_detail, detail=True, urgent=True)

    def render_info(self):
        it = self.it
        self.lbl_title.set_label(it.get("title") or "")
        self.lbl_meta.set_label("  ·  ".join(x for x in (it.get("kind"), it.get("genre"), it.get("region"),
                                                           it.get("year"), it.get("lang")) if x))
        child = self.grid.get_first_child()
        while child:
            nxt = child.get_next_sibling()
            self.grid.remove(child)
            child = nxt
        rows = [("评分", it.get("score")), ("导演", it.get("director")), ("主演", it.get("stars")),
                ("状态", " ".join(x for x in (it.get("status"), (f"每{it['update']}更新" if it.get("update")
                                                                and not it["update"].startswith("每") else
                                                                it.get("update"))) if x)),
                ("热度", f"{it['views']:,} 次观看" if it.get("views") else "")]
        r = 0
        for k, v in rows:
            if v:
                self.grid.attach(Gtk.Label(label=k, xalign=0, valign=Gtk.Align.START, css_classes=["meta-key"]),
                                 0, r, 1, 1)
                self.grid.attach(Gtk.Label(label=v, xalign=0, wrap=True, width_chars=20, max_width_chars=60),
                                 1, r, 1, 1)
                r += 1
        self.lbl_desc.set_label(it.get("desc") or "")
        self.lbl_desc.set_visible(bool(it.get("desc")))

    def on_detail(self, res, err):
        self.actions.remove(self.loading)
        if err or not res:
            self.actions.append(Gtk.Label(label=err or "获取失败", css_classes=["error"]))
            b = Gtk.Button(label="重试", css_classes=["pill"])
            b.connect("clicked", lambda *_: (self.actions.remove(b), self.actions.append(self.loading),
                                             self.win.fetcher.resolve(self.it["key"], None, self.on_detail,
                                                                      detail=True, urgent=True)))
            self.actions.append(b)
            return
        d = kubb.norm_detail(res["detail"], res["playlist"])
        for k, v in d.items():
            if v or k not in self.it:
                self.it[k] = v
        self.it["cover"] = self.it.get("cover") or d.get("cover")
        self.render_info()
        self.episodes = d["episodes"]
        playable = True
        try:
            hlsdl.parse_play(res["play"] or {})
        except Exception as e:  # noqa: BLE001
            playable = False
            self.actions.append(Gtk.Label(label=f"不能下载：{e}", css_classes=["error"], wrap=True))
        if len(self.episodes) > 1:
            self.serial = True
            self.btn_sel = Gtk.Button(label="下载所选", css_classes=["suggested-action", "pill"])
            self.btn_sel.connect("clicked", lambda *_: self.download(self.selected()))
            self.btn_all = Gtk.Button(label=f"下载全部 {len(self.episodes)} 集", css_classes=["pill"])
            self.btn_all.connect("clicked", lambda *_: self.download(self.episodes))
            self.btn_play = Gtk.Button(label="边下边播", css_classes=["pill"])
            self.btn_play.connect("clicked", lambda *_: self.play_now())
            for b in (self.btn_sel, self.btn_all, self.btn_play):
                b.set_sensitive(playable)
                self.actions.append(b)
            self.ep_title.set_label(f"剧集（共 {len(self.episodes)} 集）")
            self.ep_head.set_visible(True)
            self.ep_box.set_visible(True)
            for ep in self.episodes:
                b = Gtk.ToggleButton(label=ep["name"] or "?", css_classes=["ep-btn"], tooltip_text=ep_label(ep["name"]))
                b.ep = ep
                b.connect("toggled", lambda *_: self.update_sel())
                self.ep_btns.append(b)
                self.ep_box.append(b)
            self.mark_done()
            self.update_sel()
        else:
            self.serial = False
            ep = self.episodes[0] if self.episodes else None
            b = Gtk.Button(label="下载", css_classes=["suggested-action", "pill"])
            b.connect("clicked", lambda *_: self.download([ep] if ep else [None]))
            p = Gtk.Button(label="边下边播", css_classes=["pill"])
            p.connect("clicked", lambda *_: self.play_now())
            for x in (b, p):
                x.set_sensitive(playable)
                self.actions.append(x)
        self.win.selftest_event("detail", self)

    def selected(self):
        return [b.ep for b in self.ep_btns if b.get_active()]

    def select(self, on):
        for b in self.ep_btns:
            b.set_active(on)

    def select_new(self):
        have = self.win.known_eps(self.it["key"])
        for b in self.ep_btns:
            b.set_active(b.ep["key"] not in have)

    def update_sel(self):
        n = len(self.selected())
        self.btn_sel.set_label(f"下载所选 {n} 集" if n else "下载所选")
        self.btn_sel.set_sensitive(n > 0)
        self.btn_play.set_label("边下边播所选第一集" if n else "边下边播第 1 集")

    def mark_done(self):
        have = self.win.known_eps(self.it["key"])
        for b in self.ep_btns:
            if b.ep["key"] in have:
                b.add_css_class("ep-done")
                b.set_tooltip_text(ep_label(b.ep["name"]) + "（已在下载列表或片库里）")

    def download(self, eps):
        n = 0
        for ep in eps:
            if self.win.add_job(self.it, ep if self.serial else None, ep_key=(ep or {}).get("key")):
                n += 1
        self.mark_done()
        self.win.toast(f"已加入下载：{self.it['title']}" + (f" 共 {n} 集" if self.serial else "")
                       if n else "已经在下载列表里了")

    def play_now(self):
        if self.serial:
            sel = self.selected()
            ep = sel[0] if sel else self.episodes[0]
        else:
            ep = self.episodes[0] if self.episodes else None
        job = self.win.add_job(self.it, ep if self.serial else None, ep_key=(ep or {}).get("key"), quiet=True) \
            or self.win.find_job(self.it["key"], (ep or {}).get("key"))
        self.mark_done()
        if job:
            self.win.stream(job)


# ───────────────────────────── 下载页 ─────────────────────────────
class JobRow(Gtk.ListBoxRow):
    def __init__(self, win, job):
        super().__init__(activatable=False)
        self.win, self.job = win, job
        box = Gtk.Box(spacing=12, margin_top=8, margin_bottom=8, margin_start=10, margin_end=10)
        pic = cover_picture(48, 68)
        win.covers.load(job.meta.get("cover"), pic)
        box.append(pic)
        mid = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, hexpand=True, valign=Gtk.Align.CENTER)
        mid.append(Gtk.Label(label=job.meta["name"], xalign=0, ellipsize=3, css_classes=["heading"]))
        self.bar = Gtk.ProgressBar()
        mid.append(self.bar)
        self.status = Gtk.Label(xalign=0, wrap=True, css_classes=["caption", "dim"])
        mid.append(self.status)
        box.append(mid)
        self.b_play = self._btn("media-playback-start-symbolic", "边下边播 / 播放", lambda *_: win.stream(job))
        self.b_pause = self._btn("media-playback-pause-symbolic", "暂停", lambda *_: win.toggle_job(job))
        self.b_dir = self._btn("folder-open-symbolic", "打开所在文件夹", lambda *_: win.open_path(
            os.path.dirname(job.out_path)))
        self.b_del = self._btn("user-trash-symbolic", "从列表移除（未完成的会删掉临时文件）",
                               lambda *_: win.remove_job(job))
        for b in (self.b_play, self.b_pause, self.b_dir, self.b_del):
            box.append(b)
        self.set_child(box)
        self.update()

    def _btn(self, icon, tip, cb):
        b = Gtk.Button(icon_name=icon, tooltip_text=tip, css_classes=["flat", "circular"],
                       valign=Gtk.Align.CENTER)
        b.connect("clicked", cb)
        return b

    def update(self):
        j = self.job
        frac = j.done / j.total if j.total else 0
        self.bar.set_fraction(1.0 if j.state == "完成" else frac)
        if j.state in hlsdl.ACTIVE and j.cancel.is_set():
            txt = "正在暂停…" + ("（停好后自动继续）" if getattr(j, "resume_after", False) else "")
        elif j.state == "下载中" and j.total:
            left = (j.total - j.done) * (j.bytes / max(j.done, 1)) / max(j.speed, 1)
            txt = (f"{frac * 100:.0f}% · {j.done}/{j.total} 段 · {hlsdl.human_size(j.bytes)} · "
                   f"{hlsdl.human_size(j.speed)}/s · " + (f"约剩 {hlsdl.fmt_dur(left)}" if j.done else "正在下第一段…"))
            if j.removed_ads > 0:
                txt += f" · 已去掉 {int(j.removed_ads)} 秒广告"
        elif j.state == "下载中":
            txt = "正在读取播放列表…"
        elif j.state == "获取地址":
            txt = "正在获取播放地址…"
        elif j.state == "合并中":
            txt = "下载完了，正在合并成 MP4…"
        elif j.state == "完成":
            size = os.path.getsize(j.out_path) if os.path.exists(j.out_path) else 0
            txt = f"已完成 · {hlsdl.human_size(size)}" + (f" · 已去掉 {int(j.removed_ads)} 秒广告"
                                                          if j.removed_ads > 0 else "")
        elif j.state == "失败":
            txt = "失败：" + j.error
        elif j.state == "已暂停":
            txt = f"已暂停 · {frac * 100:.0f}%" if j.total else "已暂停"
        else:
            txt = "排队中"
        self.status.set_label(txt)
        active = (j.state in hlsdl.ACTIVE and not (j.cancel.is_set() and not getattr(j, "resume_after", False))) \
            or j.state == "排队中"
        self.b_pause.set_visible(j.state != "完成")
        self.b_pause.set_icon_name("media-playback-pause-symbolic" if active else "view-refresh-symbolic"
                                   if j.state == "失败" else "media-playback-start-symbolic")
        self.b_pause.set_tooltip_text("暂停" if active else "重试" if j.state == "失败" else "继续")
        self.b_dir.set_visible(j.state == "完成")
        self.b_play.set_sensitive(j.state != "失败")


class DownloadsPage(Gtk.Box):
    def __init__(self, win):
        super().__init__(orientation=Gtk.Orientation.VERTICAL)
        self.win = win
        bar = Gtk.Box(spacing=8, margin_top=12, margin_bottom=6, margin_start=18, margin_end=18)
        self.summary = Gtk.Label(xalign=0, hexpand=True, css_classes=["dim"])
        bar.append(self.summary)
        for label, cb in (("全部暂停", win.pause_all), ("全部继续", win.resume_all),
                          ("清除已完成", win.clear_done)):
            b = Gtk.Button(label=label, css_classes=["flat"])
            b.connect("clicked", lambda *_, cb=cb: cb())
            bar.append(b)
        self.append(bar)
        self.list = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"],
                                margin_start=18, margin_end=18, margin_bottom=18, valign=Gtk.Align.START)
        empty = Adw.StatusPage(icon_name="folder-download-symbolic", title="还没有下载任务",
                               description="在「发现」里选一部影片或剧集，点下载")
        self.stack = Gtk.Stack()
        self.stack.add_named(empty, "empty")
        self.stack.add_named(Gtk.ScrolledWindow(vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER,
                                                child=Adw.Clamp(maximum_size=1000, child=self.list)), "list")
        self.append(self.stack)

    def refresh_summary(self):
        jobs = self.win.jobs
        self.stack.set_visible_child_name("list" if jobs else "empty")
        act = [j for j in jobs if j.state in hlsdl.ACTIVE]
        q = [j for j in jobs if j.state == "排队中"]
        speed = sum(j.speed for j in act if j.state == "下载中")
        parts = []
        if act:
            parts.append(f"{len(act)} 个下载中 · {hlsdl.human_size(speed)}/s")
        if q:
            parts.append(f"{len(q)} 个排队")
        done = sum(1 for j in jobs if j.state == "完成")
        if done:
            parts.append(f"{done} 个已完成")
        self.summary.set_label("   ".join(parts) or ("没有进行中的下载" if jobs else ""))


# ───────────────────────────── 片库页 ─────────────────────────────
class LibraryPage(Gtk.Box):
    def __init__(self, win):
        super().__init__(orientation=Gtk.Orientation.VERTICAL)
        self.win = win
        bar = Gtk.Box(spacing=8, margin_top=12, margin_bottom=6, margin_start=18, margin_end=18)
        self.summary = Gtk.Label(xalign=0, hexpand=True, css_classes=["dim"])
        bar.append(self.summary)
        b = Gtk.Button(label="打开下载文件夹", css_classes=["flat"])
        b.connect("clicked", lambda *_: win.open_path(win.store.out_dir))
        bar.append(b)
        b = Gtk.Button(icon_name="view-refresh-symbolic", css_classes=["flat"], tooltip_text="重新扫描")
        b.connect("clicked", lambda *_: self.refresh())
        bar.append(b)
        self.append(bar)
        self.grid = flowbox()
        self.stack = Gtk.Stack()
        self.stack.add_named(Adw.StatusPage(icon_name="video-x-generic-symbolic", title="片库是空的",
                                            description="下载完成的视频会出现在这里，点封面就能播放"), "empty")
        self.stack.add_named(Gtk.ScrolledWindow(vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER,
                                                child=self.grid), "grid")
        self.append(self.stack)

    def entries(self):
        """扫描下载文件夹（两层）里的 MP4，配上 library.json 里的信息。"""
        out, lib = [], self.win.store.library
        root = self.win.store.out_dir
        paths = set()
        if os.path.isdir(root):
            for dp, dn, fn in os.walk(root):
                if dp.count(os.sep) - root.count(os.sep) > 1:
                    continue
                for f in fn:
                    if f.endswith(".mp4") and not f.endswith(".part.mp4"):
                        paths.add(os.path.join(dp, f))
        for p in lib:
            if os.path.exists(p):
                paths.add(p)
        for p in paths:
            m = dict(lib.get(p) or {})
            m.setdefault("name", os.path.splitext(os.path.basename(p))[0])
            m["path"] = p
            m["mtime"] = os.path.getmtime(p)
            m["size"] = os.path.getsize(p)
            out.append(m)
        out.sort(key=lambda m: (-(m.get("added") or m["mtime"])))
        return out

    def refresh(self):
        child = self.grid.get_first_child()
        while child:
            nxt = child.get_next_sibling()
            self.grid.remove(child)
            child = nxt
        ents = self.entries()
        self.stack.set_visible_child_name("grid" if ents else "empty")
        total = sum(e["size"] for e in ents)
        self.summary.set_label(f"{len(ents)} 个视频 · {hlsdl.human_size(total)} · 保存在 "
                               + self.win.store.out_dir.replace(os.path.expanduser("~"), "~") if ents else "")
        for e in ents:
            it = dict(title=e["name"], cover=e.get("cover"), status=e.get("ep_label") or "",
                      year="", region="", kind="")
            box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, halign=Gtk.Align.CENTER, width_request=162)
            c = card(it, self.win.covers, lambda _it, e=e: self.win.play_library(e))
            box.append(c)
            row = Gtk.Box(spacing=0, margin_start=8, margin_end=4)
            pos = self.win.store.get_pos(e["path"])
            info = hlsdl.human_size(e["size"]) + (f" · 看到 {hlsdl.fmt_dur(pos)}" if pos > 5 else "")
            row.append(Gtk.Label(label=info, css_classes=["caption", "dim"], hexpand=True, xalign=0))
            mb = Gtk.MenuButton(icon_name="view-more-symbolic", css_classes=["flat", "circular"])
            pop = Gtk.Popover()
            pb = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
            for label, cb in (("打开所在文件夹", lambda *_, e=e: self.win.open_path(os.path.dirname(e["path"]))),
                              ("移到回收站", lambda *_, e=e: self.win.trash(e["path"]))):
                b = Gtk.Button(label=label, css_classes=["flat"])
                b.connect("clicked", lambda _b, cb=cb, pop=pop: (pop.popdown(), cb()))
                pb.append(b)
            pop.set_child(pb)
            mb.set_popover(pop)
            row.append(mb)
            box.append(row)
            self.grid.append(box)


# ───────────────────────────── 主窗口 ─────────────────────────────
class Window(Adw.ApplicationWindow):
    def __init__(self, app):
        super().__init__(application=app, title="爱壹夏", default_width=1320, default_height=860)
        self.store = Store()
        self.covers = Covers()
        self.fetcher = Fetcher()
        self.server = StreamServer()
        self.jobs = []
        self.rows = {}
        self.players = []

        hb = Adw.HeaderBar()
        self.stack = Adw.ViewStack(vexpand=True, css_classes=["mask"])
        sw = Adw.ViewSwitcher(stack=self.stack, policy=Adw.ViewSwitcherPolicy.WIDE)
        hb.set_title_widget(sw)
        self.back = Gtk.Button(icon_name="go-previous-symbolic", tooltip_text="返回", visible=False)
        self.back.connect("clicked", lambda *_: self.nav.pop())
        hb.pack_start(self.back)
        menu = Gio.Menu()
        menu.append("设置", "win.prefs")
        menu.append("打开下载文件夹", "win.opendir")
        menu.append("快捷键（播放器）", "win.keys")
        menu.append("关于爱壹夏", "win.about")
        hb.pack_end(Gtk.MenuButton(icon_name="open-menu-symbolic", menu_model=menu, tooltip_text="菜单"))
        gear = Gtk.Button(icon_name="emblem-system-symbolic", tooltip_text="设置")
        gear.connect("clicked", lambda *_: self.prefs())
        hb.pack_end(gear)
        for name, cb in (("prefs", self.prefs), ("opendir", lambda *_: self.open_path(self.store.out_dir)),
                         ("about", self.about), ("keys", self.show_keys)):
            a = Gio.SimpleAction.new(name, None)
            a.connect("activate", lambda _a, _p, cb=cb: cb())
            self.add_action(a)

        # 发现（带详情页的导航）
        self.discover = DiscoverPage(self)
        self.nav = Adw.NavigationView()
        self.nav.add(Adw.NavigationPage(title="发现", tag="home", child=self.discover))
        self.nav.connect("notify::visible-page", lambda *_: self.back.set_visible(
            self.nav.get_visible_page().get_tag() != "home" and self.stack.get_visible_child_name() == "discover"))
        self.stack.add_titled_with_icon(self.nav, "discover", "发现", "system-search-symbolic")
        self.downloads = DownloadsPage(self)
        self.stack.add_titled_with_icon(self.downloads, "downloads", "下载", "folder-download-symbolic")
        self.library = LibraryPage(self)
        self.stack.add_titled_with_icon(self.library, "library", "片库", "video-x-generic-symbolic")
        self.stack.connect("notify::visible-child-name", self.on_tab)

        # 隐藏浏览器垫在最底下：有真实大小（网页才正常加载），但被正常界面完全盖住
        self.toasts = Adw.ToastOverlay(child=self.stack)
        base = Gtk.Overlay()
        hidden = Gtk.Box(can_target=False, can_focus=False)
        hidden.append(self.fetcher.view)
        self.fetcher.holder = hidden
        base.set_child(hidden)
        base.add_overlay(self.toasts)
        tv = Adw.ToolbarView(content=base)
        tv.add_top_bar(hb)
        self.set_content(tv)
        self.connect("close-request", self.on_close)

        self.load_jobs()
        self.downloads.refresh_summary()
        GLib.timeout_add_seconds(1, self.tick)
        if SELFTEST:
            os.makedirs(SELFTEST, exist_ok=True)
            self._st = dict(step=0)

    # ── 小工具 ──
    def toast(self, text, t=3):
        self.toasts.add_toast(Adw.Toast(title=text, timeout=t))

    def open_path(self, path):
        os.makedirs(path, exist_ok=True) if not os.path.splitext(path)[1] else None
        Gtk.FileLauncher.new(Gio.File.new_for_path(path)).launch(self, None, None, None)

    def trash(self, path):
        try:
            Gio.File.new_for_path(path).trash(None)
            self.store.library.pop(path, None)
            self.store.save_library()
            self.toast("已移到回收站，可以在回收站里恢复")
        except GLib.Error as e:
            self.toast("删除失败：" + e.message)
        self.library.refresh()

    def on_tab(self, *_):
        name = self.stack.get_visible_child_name()
        self.back.set_visible(name == "discover" and self.nav.get_visible_page().get_tag() != "home")
        if name == "library":
            self.library.refresh()

    def open_detail(self, it):
        self.nav.push(DetailPage(self, it))

    # ── 任务 ──
    def job_id(self, key, ep_key):
        return f"{key}_{ep_key or 'm'}"

    def find_job(self, key, ep_key):
        jid = self.job_id(key, ep_key)
        return next((j for j in self.jobs if j.meta["id"] == jid), None)

    def known_eps(self, key):
        have = {j.meta.get("ep_key") for j in self.jobs if j.meta["key"] == key and j.state != "失败"}
        have |= {m.get("ep_key") for p, m in self.store.library.items()
                 if m.get("key") == key and os.path.exists(p)}
        return have

    def out_path_for(self, it, ep):
        out, title = self.store.out_dir, hlsdl.safe_name(it.get("title") or "视频")
        if ep:
            folder = os.path.join(out, title) if self.store.settings.get("series_folder", True) else out
            return os.path.join(folder, hlsdl.safe_name(f"{title} {ep_label(ep['name'])}") + ".mp4")
        return os.path.join(out, title + ".mp4")

    def add_job(self, it, ep, ep_key=None, quiet=False):
        jid = self.job_id(it["key"], ep_key)
        if self.find_job(it["key"], ep_key):
            return None
        out = self.out_path_for(it, ep)
        if os.path.exists(out) and out in self.store.library:
            if not quiet:
                self.toast(f"已经下载过：{os.path.basename(out)}")
            return None
        meta = dict(id=jid, key=it["key"], ep_key=ep_key, ep_name=(ep or {}).get("name", ""),
                    title=it.get("title", ""), cover=it.get("cover", ""),
                    name=it.get("title", "") + (f" {ep_label(ep['name'])}" if ep else ""),
                    out=out, added=time.time())
        job = self.make_job(meta)
        self.save_jobs()
        self.pump()
        return job

    def make_job(self, meta, state="排队中"):
        s = self.store.settings
        limit = int(os.environ["AYX_SELFTEST_SEGS"]) if os.environ.get("AYX_SELFTEST_SEGS") else None
        job = hlsdl.Job(meta, meta["out"], os.path.join(CACHE, "work", meta["id"]), threads=int(s["threads"]),
                        skip_start=s["skip_start"], skip_mid=s["skip_mid"],
                        progress=lambda j: GLib.idle_add(self.on_job, j), limit=limit)
        job.state = state
        job.last_state = state
        self.jobs.append(job)
        row = JobRow(self, job)
        self.rows[meta["id"]] = row
        self.downloads.list.append(row)
        self.downloads.refresh_summary()
        return job

    def pump(self):
        """按「同时下载数」启动排队中的任务。"""
        limit = int(self.store.settings["concurrent"])
        running = sum(1 for j in self.jobs if j.state in hlsdl.ACTIVE)
        for j in self.jobs:
            if running >= limit:
                break
            if j.state == "排队中":
                self.start_job(j)
                running += 1

    def start_job(self, job):
        s = self.store.settings
        job.skip_start, job.skip_mid, job.threads = s["skip_start"], s["skip_mid"], int(s["threads"])
        job.state = "获取地址"
        job.req_id = getattr(job, "req_id", 0) + 1
        rid = job.req_id
        self.on_job(job)

        def got(res, err):
            # 等地址的时候被暂停 / 移除了，或者暂停后又继续、已经发了新的请求：这次的结果作废
            if job.state != "获取地址" or job.req_id != rid:
                return
            if err or not res:
                job.error = err or "获取失败"
                job.state = "失败"
                self.on_job(job)
                return
            job.start(res["play"] or {}, res["play_url"])
        self.fetcher.resolve(job.meta["key"], job.meta.get("ep_key"), got, urgent=getattr(job, "_urgent", False))

    def toggle_job(self, job):
        if job.state in hlsdl.ACTIVE and job.cancel.is_set():     # 正在暂停：停好后自动继续
            job.resume_after = not getattr(job, "resume_after", False)
            self.on_job(job)
            return
        if job.state in hlsdl.ACTIVE:
            job.pause()
            if job.state == "获取地址":
                job.state = "已暂停"
                self.on_job(job)
        elif job.state == "排队中":
            job.state = "已暂停"
            self.on_job(job)
        elif job.state in ("已暂停", "失败"):
            job.state = "排队中"
            self.on_job(job)
            self.pump()

    def remove_job(self, job):
        if job.state != "完成":
            job.discard()
        job.state = "已移除"
        self.jobs.remove(job)
        row = self.rows.pop(job.meta["id"], None)
        if row:
            self.downloads.list.remove(row)
        self.save_jobs()
        self.downloads.refresh_summary()
        self.pump()

    def pause_all(self):
        for j in list(self.jobs):
            if j.state in hlsdl.ACTIVE or j.state == "排队中":
                self.toggle_job(j)

    def resume_all(self):
        for j in self.jobs:
            if j.state in ("已暂停", "失败"):
                j.state = "排队中"
                self.on_job(j)
        self.pump()

    def clear_done(self):
        for j in [j for j in self.jobs if j.state == "完成" and j.viewers <= 0]:
            self.remove_job(j)

    def on_job(self, job):
        row = self.rows.get(job.meta["id"])
        if row:
            row.update()
        if job.state == "已暂停" and getattr(job, "resume_after", False):
            job.resume_after = False
            job.state = "排队中"
            if row:
                row.update()
        if job.state != getattr(job, "last_state", None):
            job.last_state = job.state
            if job.state == "完成":
                self.add_to_library(job)
                self.notify_done(job)
            if job.state in ("完成", "失败", "已暂停"):
                self.pump()
            self.save_jobs()
            self.downloads.refresh_summary()
        return False

    def add_to_library(self, job):
        m = job.meta
        self.store.library[job.out_path] = dict(name=m["name"], title=m["title"], key=m["key"],
                                                ep_key=m.get("ep_key"), ep_name=m.get("ep_name"),
                                                ep_label=ep_label(m.get("ep_name")) if m.get("ep_name") else "",
                                                cover=m.get("cover"), added=time.time())
        self.store.save_library()

    def notify_done(self, job):
        if not self.store.settings.get("notify", True) or self.is_active():
            self.toast(f"下载完成：{job.meta['name']}")
            return
        n = Gio.Notification.new("下载完成")
        n.set_body(job.meta["name"])
        self.get_application().send_notification(f"done-{job.meta['id']}", n)

    def save_jobs(self):
        out = []
        for j in self.jobs:
            m = dict(j.meta)
            m["state"] = "完成" if j.state == "完成" else ("失败" if j.state == "失败" else
                                                          "已暂停" if j.state == "已暂停" else "排队中")
            m["error"] = j.error
            out.append(m)
        _save(os.path.join(DATA, "jobs.json"), out)

    def load_jobs(self):
        for m in _load(os.path.join(DATA, "jobs.json"), []):
            st = m.get("state", "排队中")
            if st == "完成" and not os.path.exists(m.get("out", "")):
                continue
            if st == "排队中" and not self.store.settings.get("resume_on_start", True):
                st = "已暂停"
            job = self.make_job(m, st)
            job.error = m.get("error", "")
            if st == "完成":
                job.total = 1
                job.ready = {0}
            self.rows[m["id"]].update()
        self.pump()

    def tick(self):
        self.downloads.refresh_summary()
        return True

    # ── 播放 ──
    def stream(self, job):
        """边下边播：任务还没开始就马上开始，等播放列表就绪后打开播放器。"""
        if job.state == "完成" and os.path.exists(job.out_path):
            self.open_player([dict(title=job.meta["name"], uri=Gio.File.new_for_path(job.out_path).get_uri(),
                                   key=job.out_path)], 0)
            return
        if job.state in ("排队中", "已暂停", "失败"):
            job._urgent = True
            if job.state != "排队中":
                job.state = "排队中"
            self.start_job(job)
        self.toast(f"正在准备播放：{job.meta['name']}", 2)
        t0 = time.time()

        def wait():
            if job.state == "下载中" and job.pl and job.order:
                job.viewers += 1
                self.open_player([dict(title=job.meta["name"] + "（边下边播）",
                                       uri=self.server.url_for(job.meta["id"], job),
                                       key=job.out_path, job=job)], 0)
                return False
            if job.state == "完成":
                self.stream(job)
                return False
            if job.state in ("失败", "已暂停") or time.time() - t0 > 60:
                self.toast("播放准备失败：" + (job.error or "超时"))
                return False
            return True
        GLib.timeout_add(400, wait)

    def play_library(self, e):
        """片库：同一部剧的其他集一起放进播放列表，按集数排序。"""
        ents = self.library.entries()
        if e.get("key") and e.get("ep_key"):
            same = [x for x in ents if x.get("key") == e["key"]]
            same.sort(key=lambda x: (int(x["ep_name"]) if str(x.get("ep_name") or "").isdigit() else 10 ** 6,
                                     x.get("ep_name") or ""))
        else:
            same = [e]
        items = [dict(title=x["name"], uri=Gio.File.new_for_path(x["path"]).get_uri(), key=x["path"])
                 for x in same]
        self.open_player(items, next(i for i, x in enumerate(same) if x["path"] == e["path"]))

    def open_player(self, items, idx):
        def closed(item):
            job = item.get("job")
            if job:
                job.viewers -= 1
                job.cleanup()
            self.store.save_settings()
        w = player.PlayerWindow(self, items, idx, self.store, on_close=closed)
        w.set_application(self.get_application())
        self.players.append(w)
        w.connect("destroy", lambda *_: self.players.remove(w) if w in self.players else None)
        w.present()
        self.selftest_event("player", w)

    # ── 设置 / 关于 ──
    def prefs(self):
        s = self.store.settings
        dlg = Adw.PreferencesDialog(title="设置")
        page = Adw.PreferencesPage(title="设置", icon_name="emblem-system-symbolic")
        g = Adw.PreferencesGroup(title="广告", description="只影响之后开始下载的视频")

        def switch(group, key, title, sub):
            r = Adw.SwitchRow(title=title, subtitle=sub, active=bool(s.get(key)))
            r.connect("notify::active", lambda row, _p: (s.__setitem__(key, row.get_active()),
                                                         self.store.save_settings()))
            group.add(r)
        switch(g, "skip_start", "自动跳过开头广告",
               "不下载片头贴片广告（站点在正片前插播的约 20 秒广告），以及视频流开头插入的广告段")
        switch(g, "skip_mid", "自动跳过片中广告",
               "识别并去掉视频流中间插入的广告段（与正片来源不同、被分段标记隔开的短片段）")
        page.add(g)

        g = Adw.PreferencesGroup(title="下载")
        for key, title, sub, lo, hi in (("concurrent", "同时下载", "同时进行的下载任务数", 1, 5),
                                        ("threads", "每个任务的线程数", "越多越快，网络不稳时可调小", 2, 16)):
            r = Adw.SpinRow.new_with_range(lo, hi, 1)
            r.set_title(title)
            r.set_subtitle(sub)
            r.set_value(int(s[key]))
            r.connect("notify::value", lambda row, _p, key=key: (s.__setitem__(key, int(row.get_value())),
                                                                self.store.save_settings(), self.pump()))
            g.add(r)
        self.dir_row = Adw.ActionRow(title="下载文件夹", subtitle=self.store.out_dir)
        b = Gtk.Button(label="更改", valign=Gtk.Align.CENTER)
        b.connect("clicked", lambda *_: self.choose_dir(dlg))
        self.dir_row.add_suffix(b)
        g.add(self.dir_row)
        switch(g, "series_folder", "剧集单独建文件夹", "每部剧的各集放进以剧名命名的文件夹")
        switch(g, "resume_on_start", "启动时继续未完成的下载", "关闭后，上次没下完的任务会显示为已暂停")
        switch(g, "notify", "下载完成时发通知", "窗口不在前台时用系统通知提醒")
        page.add(g)

        g = Adw.PreferencesGroup(title="播放")
        switch(g, "remember_pos", "记住播放进度", "下次打开同一个视频时从上次的位置继续")
        switch(g, "auto_next", "自动播放下一集", "一集放完后接着放片库里的下一集")
        page.add(g)
        dlg.add(page)
        dlg.present(self)

    def choose_dir(self, parent):
        d = Gtk.FileDialog(title="选择下载文件夹")
        os.makedirs(self.store.out_dir, exist_ok=True)
        d.set_initial_folder(Gio.File.new_for_path(self.store.out_dir))

        def done(dlg, res):
            try:
                f = dlg.select_folder_finish(res)
            except GLib.Error:
                return
            self.store.settings["out_dir"] = f.get_path()
            self.store.save_settings()
            self.dir_row.set_subtitle(f.get_path())
        d.select_folder(self, None, done)

    def show_keys(self):
        dlg = Adw.AlertDialog(heading="播放器快捷键", body=(
            "空格　播放 / 暂停\n←  →　后退 / 快进 10 秒（加 Shift 为 30 秒）\n↑  ↓　音量\n"
            "F / 双击画面　全屏\nM　静音\nN / P　下一集 / 上一集\n[  ]　减速 / 加速（1×、1.5×、2×、3×、4×）\nEsc　退出全屏 / 关闭播放器"))
        dlg.add_response("ok", "知道了")
        dlg.present(self)

    def about(self):
        a = Adw.AboutDialog(application_name="爱壹夏", application_icon=APP_ID, version=VERSION,
                            comments="爱壹帆（kubb.tv）的纯净客户端：搜索、看信息、下载，用自带播放器观看，"
                                     "支持边下边播。仅供个人离线观看。",
                            developer_name="pepsi")
        a.present(self)

    def on_close(self, *_):
        for j in self.jobs:
            if j.state in hlsdl.ACTIVE:
                j.pause()
        self.save_jobs()
        self.store.save_settings()
        for p in list(self.players):
            p.close()
        return False

    # ── 自测：自动走一遍流程并截图 ──
    def shot(self, widget, name):
        try:
            p = Gtk.WidgetPaintable.new(widget)
            snap = Gtk.Snapshot()
            p.snapshot(snap, widget.get_width(), widget.get_height())
            node = snap.to_node()
            tex = widget.get_native().get_renderer().render_texture(node, None)
            tex.save_to_png(os.path.join(SELFTEST, name + ".png"))
            print("shot", name, flush=True)
        except Exception as e:  # noqa: BLE001
            print("shot failed", name, e, flush=True)

    def selftest_event(self, what, arg):
        if not SELFTEST:
            return
        st = self._st
        if what == "discover" and st["step"] == 0:
            st["step"] = 1
            GLib.timeout_add(2500, lambda: (self.shot(self, "1-discover"),
                                            self.discover.entry.set_text(os.environ.get("AYX_Q", "梦响年代")),
                                            self.discover.do_search(os.environ.get("AYX_Q", "梦响年代"))) and False)
        elif what == "discover" and st["step"] == 1:
            st["step"] = 2
            GLib.timeout_add(2000, lambda: (self.shot(self, "2-search"),
                                            self.discover.grid.get_child_at_index(0).get_child().emit("clicked"))
                             and False)
        elif what == "detail" and st["step"] == 2:
            st["step"] = 3
            page = arg

            def go():
                self.shot(self, "3-detail")
                if getattr(page, "serial", False):
                    for b in page.ep_btns[:2]:
                        b.set_active(True)
                    page.download(page.selected())
                    job = self.find_job(page.it["key"], page.ep_btns[0].ep["key"])
                else:
                    page.download([None])
                    job = self.find_job(page.it["key"], None)
                self.stack.set_visible_child_name("downloads")
                GLib.timeout_add(1500, lambda: self.stream(job) and False)
                other = [j for j in self.jobs if j is not job]
                if other:       # 暂停 / 继续测试
                    o = other[0]
                    GLib.timeout_add(int(os.environ.get("AYX_PAUSE_MS", "9000")), lambda: (print("pause test: pause at", o.state, o.done, flush=True),
                                                    self.toggle_job(o)) and False)
                    GLib.timeout_add(int(os.environ.get("AYX_PAUSE_MS", "9000")) + int(os.environ.get("AYX_RESUME_MS", "1500")), lambda: (print("pause test: resume at", o.state, o.done, flush=True),
                                                     self.toggle_job(o)) and False)
                return False
            GLib.timeout_add(2500, go)
        elif what == "player" and st["step"] == 3:
            st["step"] = 4
            w = arg

            if os.environ.get("AYX_SPEED"):          # 倍速测试：切到指定倍速，量播放位置前进的速度
                def sp():
                    w.set_rate(float(os.environ["AYX_SPEED"]))
                    GLib.timeout_add(1500, lambda: setattr(w, "_sp0", (w.position(), time.time())) and False)
                    return False
                GLib.timeout_add(3000, sp)
            if os.environ.get("AYX_SEEK"):
                GLib.timeout_add(5000, lambda: (print("seek to", os.environ["AYX_SEEK"], flush=True),
                                                w.seek(float(os.environ["AYX_SEEK"]))) and False)

            def after():
                print("player pos", w.position(), "dur", w.duration, flush=True)
                if getattr(w, "_sp0", None):
                    p0, t0 = w._sp0
                    print(f"speed check: rate={w.rate} measured {(w.position() - p0) / (time.time() - t0):.2f}x", flush=True)
                w.show_controls(stay=True)
                GLib.timeout_add(600, lambda: self.shot(w, "4-player") and False)
                GLib.timeout_add(900, lambda: (self.shot(self, "5-downloads"), w.close()) and False)
                GLib.timeout_add(1000, self._st_wait)
                return False
            GLib.timeout_add(int(os.environ.get("AYX_PLAY_SECS", "10")) * 1000, after)

    def _st_wait(self):
        busy = [j for j in self.jobs if j.state in hlsdl.ACTIVE or j.state == "排队中"]
        n = self._st.get("w", 0)
        if busy and n < 120:
            self._st["w"] = n + 1
            return True
        self.shot(self, "6-downloads-done")
        self.stack.set_visible_child_name("library")
        GLib.timeout_add(2500, lambda: (self.shot(self, "7-library"), self.prefs()) and False)
        GLib.timeout_add(4500, lambda: (self.shot(self, "8-settings"), self._st_end()) and False)
        return False

    def _st_end(self):
        for j in self.jobs:
            print("job", j.meta["name"], j.state, j.done, j.total, j.error, j.out_path, flush=True)
        self.get_application().quit()


class App(Adw.Application):
    def __init__(self):
        flags = Gio.ApplicationFlags.NON_UNIQUE if SELFTEST else Gio.ApplicationFlags.DEFAULT_FLAGS
        super().__init__(application_id=APP_ID, flags=flags)

    def do_startup(self):
        Adw.Application.do_startup(self)
        for d in (DATA, CACHE):
            os.makedirs(d, exist_ok=True)
        prov = Gtk.CssProvider()
        prov.load_from_string(CSS)
        Gtk.StyleContext.add_provider_for_display(Gdk.Display.get_default(), prov,
                                                  Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
        player.install_css()

    def do_activate(self):
        w = self.get_active_window() or Window(self)
        w.present()


if __name__ == "__main__":
    sys.exit(App().run([sys.argv[0]]))
