#!/usr/bin/python3
"""爱壹夏 —— 在 Linux 上浏览爱壹帆（kubb.tv），一键把正在看的影片下载成 MP4。

做法：左边是内嵌浏览器，正常打开网站；页面里注入一小段脚本，记录播放器请求的播放接口
（/v3/video/play）返回的数据和分片地址上的令牌参数，右边就能直接下载这个视频。"""
import json
import os
import sys
import time

# 这台机器的 AMD 显卡 + WebKit 的 DMABUF 渲染会崩溃，关掉它
os.environ.setdefault("WEBKIT_DISABLE_DMABUF_RENDERER", "1")
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import gi  # noqa: E402

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
gi.require_version("WebKit", "6.0")
from gi.repository import Adw, Gdk, Gio, GLib, Gtk, WebKit  # noqa: E402

import hlsdl  # noqa: E402

VERSION = "1.0"
APP_ID = "local.AiYiXia"
HOME_URL = "https://www.kubb.tv/"
DATA = os.path.expanduser("~/.local/share/aiyixia")
CACHE = os.path.expanduser("~/.cache/aiyixia")
CONF = os.path.expanduser("~/.config/aiyixia/settings.json")
DEFAULT_OUT = os.path.join(GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_VIDEOS)
                           or os.path.expanduser("~/Videos"), "爱壹夏")

HOOK_JS = r"""
(function () {
  if (window.__aiyixia) return; window.__aiyixia = 1;
  const post = o => { try { window.webkit.messageHandlers.aiyixia.postMessage(JSON.stringify(o)); } catch (e) {} };
  const abs = u => { try { return new URL(String(u), location.href).href; } catch (e) { return String(u); } };
  const isPlay = u => /\/v3\/video\/play(\?|$)/.test(u);
  let lastVV = '';
  const seen = u => {
    if (/\.ts(\?|$)/.test(u) && /[?&]vv=/.test(u)) {
      const vv = new URL(u).searchParams.get('vv');
      if (vv !== lastVV) { lastVV = vv; post({t: 'ts', url: u, page: location.href}); }
    }
  };
  const sendPlay = (u, body) => post({t: 'play', url: u, body: body, page: location.href, title: document.title});
  const oOpen = XMLHttpRequest.prototype.open, oSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (m, u) { this.__ayx = abs(u); seen(this.__ayx); return oOpen.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function () {
    if (isPlay(this.__ayx || '')) {
      const x = this;
      x.addEventListener('load', () => {
        let b = null;
        try { b = (x.responseType === '' || x.responseType === 'text') ? x.responseText : JSON.stringify(x.response); } catch (e) {}
        sendPlay(x.__ayx, b);
      });
    }
    return oSend.apply(this, arguments);
  };
  const oFetch = window.fetch;
  window.fetch = function (i, init) {
    const u = abs(typeof i === 'string' ? i : (i && i.url) || '');
    seen(u);
    const p = oFetch.apply(this, arguments);
    if (isPlay(u)) p.then(r => r.clone().text()).then(b => sendPlay(u, b)).catch(() => {});
    return p;
  };
})();
"""

CSS = """
.sidebar { background: @view_bg_color; }
.vtitle { font-size: 15pt; font-weight: 700; }
.dim { opacity: .65; }
.jobtitle { font-weight: 600; }
"""


def load_conf():
    try:
        with open(CONF) as f:
            return json.load(f)
    except Exception:  # noqa: BLE001
        return {}


def save_conf(c):
    os.makedirs(os.path.dirname(CONF), exist_ok=True)
    with open(CONF, "w") as f:
        json.dump(c, f, ensure_ascii=False, indent=1)


def clean_title(t):
    for suf in ("-免费在线观看-酷播", "-免费在线观看-爱壹帆", "-在线观看", "-酷播", "-爱壹帆"):
        if suf in t:
            t = t.split(suf)[0]
    return t.strip() or "视频"


def human_size(b):
    for u in ("B", "KB", "MB", "GB"):
        if b < 1024 or u == "GB":
            return f"{b:.0f} {u}" if u in ("B", "KB") else f"{b:.1f} {u}"
        b /= 1024


# ───────────────────────────── 下载列表里的一行 ─────────────────────────────
class JobRow(Gtk.ListBoxRow):
    def __init__(self, job):
        super().__init__(activatable=False)
        self.job = job
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6,
                      margin_top=10, margin_bottom=10, margin_start=12, margin_end=12)
        top = Gtk.Box(spacing=6)
        self.title = Gtk.Label(label=job.title, xalign=0, hexpand=True,
                               ellipsize=3, css_classes=["jobtitle"])
        top.append(self.title)
        self.btn_play = Gtk.Button(icon_name="media-playback-start-symbolic", tooltip_text="播放",
                                   css_classes=["flat", "circular"], visible=False)
        self.btn_play.connect("clicked", lambda *_: self._open(job.output))
        self.btn_dir = Gtk.Button(icon_name="folder-open-symbolic", tooltip_text="打开所在文件夹",
                                  css_classes=["flat", "circular"], visible=False)
        self.btn_dir.connect("clicked", lambda *_: self._open(os.path.dirname(job.output)))
        self.btn_stop = Gtk.Button(icon_name="process-stop-symbolic", tooltip_text="取消下载",
                                   css_classes=["flat", "circular"])
        self.btn_stop.connect("clicked", self._stop)
        for b in (self.btn_play, self.btn_dir, self.btn_stop):
            top.append(b)
        box.append(top)
        self.bar = Gtk.ProgressBar()
        box.append(self.bar)
        self.status = Gtk.Label(xalign=0, wrap=True, css_classes=["caption", "dim"])
        box.append(self.status)
        self.set_child(box)
        self.update()

    def _stop(self, *_):
        j = self.job
        if j.thread is None:          # 还在排队，直接标记取消
            j.cancel.set()
            j.state = "已取消"
            self.update()
            self.get_root().pump()
        else:
            j.stop()

    def _open(self, path):
        Gtk.FileLauncher.new(Gio.File.new_for_path(path)).launch(self.get_root(), None, None, None)

    def update(self):
        j = self.job
        frac = j.done / j.total if j.total else 0
        self.bar.set_fraction(1.0 if j.state == "完成" else frac)
        if j.state == "下载中":
            if j.total:
                left = (j.total - j.done) * (j.bytes / max(j.done, 1)) / max(j.speed, 1)
                txt = (f"{frac * 100:.0f}% · {j.done}/{j.total} 个分片 · {human_size(j.bytes)} · "
                       f"{human_size(j.speed)}/s · 约剩 {hlsdl.fmt_dur(left)}")
            else:
                txt = "正在读取播放列表…"
        elif j.state == "合并中":
            txt = "下载完了，正在合并成 MP4…"
        elif j.state == "完成":
            txt = f"已完成 · {human_size(os.path.getsize(j.output))} · {hlsdl.fmt_dur(j.duration)}\n{j.output}"
        elif j.state == "失败":
            txt = "失败：" + j.error
        else:
            txt = j.state
        self.status.set_label(txt)
        done = j.state in ("完成", "失败", "已取消")
        self.btn_stop.set_visible(not done)
        self.btn_play.set_visible(j.state == "完成")
        self.btn_dir.set_visible(j.state == "完成")


# ───────────────────────────── 主窗口 ─────────────────────────────
class Window(Adw.ApplicationWindow):
    def __init__(self, app):
        super().__init__(application=app, title="爱壹夏", default_width=1500, default_height=900)
        self.conf = load_conf()
        self.cur = None          # 当前页面识别到的视频：dict(page, url, json, title, m3u8, extra, pl)
        self.ts_extra = {}       # 页面 → 播放器分片请求上的 vv/pub
        self.jobs = []
        self.episodes = []       # 当前剧集的所有集：[(网址, 集名)]
        self.batch = []          # 「下载全部」还没打开的集
        self.batch_timer = 0

        # 浏览器
        sess = WebKit.NetworkSession.new(os.path.join(DATA, "data"), os.path.join(CACHE, "web"))
        sess.get_cookie_manager().set_persistent_storage(os.path.join(DATA, "cookies.sqlite"),
                                                         WebKit.CookiePersistentStorage.SQLITE)
        ucm = WebKit.UserContentManager()
        ucm.add_script(WebKit.UserScript.new(HOOK_JS, WebKit.UserContentInjectedFrames.ALL_FRAMES,
                                             WebKit.UserScriptInjectionTime.START, None, None))
        ucm.register_script_message_handler("aiyixia", None)
        ucm.connect("script-message-received::aiyixia", self.on_message)
        self.web = WebKit.WebView(network_session=sess, user_content_manager=ucm, hexpand=True, vexpand=True)
        st = self.web.get_settings()
        st.set_hardware_acceleration_policy(WebKit.HardwareAccelerationPolicy.NEVER)
        st.set_javascript_can_open_windows_automatically(False)
        st.set_enable_developer_extras(True)
        st.set_media_playback_requires_user_gesture(False)
        self.web.connect("create", self.on_new_window)
        self.web.connect("notify::uri", self.on_uri)
        self.web.connect("notify::estimated-load-progress", self.on_progress)

        # 标题栏
        hb = Adw.HeaderBar()
        nav = Gtk.Box(css_classes=["linked"])
        for icon, tip, cb in (("go-previous-symbolic", "后退", lambda *_: self.web.go_back()),
                              ("go-next-symbolic", "前进", lambda *_: self.web.go_forward()),
                              ("view-refresh-symbolic", "刷新", lambda *_: self.web.reload()),
                              ("go-home-symbolic", "首页", lambda *_: self.web.load_uri(HOME_URL))):
            b = Gtk.Button(icon_name=icon, tooltip_text=tip)
            b.connect("clicked", cb)
            nav.append(b)
        hb.pack_start(nav)
        self.addr = Gtk.Entry(placeholder_text="粘贴爱壹帆的播放页链接，回车打开", hexpand=True,
                              width_chars=60, input_purpose=Gtk.InputPurpose.URL)
        self.addr.connect("activate", self.on_addr)
        hb.set_title_widget(self.addr)
        menu = Gio.Menu()
        menu.append("更改下载文件夹…", "win.outdir")
        menu.append("打开下载文件夹", "win.opendir")
        menu.append("关于爱壹夏", "win.about")
        hb.pack_end(Gtk.MenuButton(icon_name="open-menu-symbolic", menu_model=menu, tooltip_text="菜单"))
        for name, cb in (("outdir", self.choose_dir), ("opendir", self.open_dir), ("about", self.about)):
            a = Gio.SimpleAction.new(name, None)
            a.connect("activate", cb)
            self.add_action(a)

        # 右侧面板
        side = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, css_classes=["sidebar"],
                       margin_top=16, margin_bottom=16, margin_start=16, margin_end=16)
        cap = Gtk.Label(label="当前视频", xalign=0, css_classes=["heading", "dim"])
        side.append(cap)
        self.v_title = Gtk.Label(label="还没有识别到视频", xalign=0, wrap=True, css_classes=["vtitle"])
        side.append(self.v_title)
        self.v_info = Gtk.Label(label="在左边打开任意影片或剧集的播放页，我会自动识别。",
                                xalign=0, wrap=True, css_classes=["dim"])
        side.append(self.v_info)
        self.btn_dl = Gtk.Button(label="下载这个视频", sensitive=False,
                                 css_classes=["suggested-action", "pill"], margin_top=4)
        self.btn_dl.connect("clicked", self.on_download)
        side.append(self.btn_dl)
        self.btn_all = Gtk.Button(label="下载全部剧集", visible=False, css_classes=["pill"])
        self.btn_all.connect("clicked", self.on_download_all)
        side.append(self.btn_all)
        self.batch_lbl = Gtk.Label(xalign=0, wrap=True, visible=False, css_classes=["caption", "dim"])
        side.append(self.batch_lbl)
        side.append(Gtk.Separator(margin_top=8))
        side.append(Gtk.Label(label="下载列表", xalign=0, css_classes=["heading", "dim"]))
        self.list = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"])
        self.empty = Gtk.Label(label="还没有下载任务", css_classes=["dim"], margin_top=12)
        self.list.set_placeholder(self.empty)
        sc = Gtk.ScrolledWindow(vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER)
        sc.set_child(self.list)
        side.append(sc)
        self.dir_lbl = Gtk.Label(xalign=0, wrap=True, css_classes=["caption", "dim"])
        side.append(self.dir_lbl)
        self.update_dir_label()

        paned = Gtk.Paned(orientation=Gtk.Orientation.HORIZONTAL, shrink_end_child=False,
                          resize_end_child=False, wide_handle=True)
        self.webbox = Gtk.Overlay()
        self.webbox.set_child(self.web)
        self.loadbar = Gtk.ProgressBar(valign=Gtk.Align.START, css_classes=["osd"], visible=False)
        self.webbox.add_overlay(self.loadbar)
        paned.set_start_child(self.webbox)
        sw = Gtk.ScrolledWindow(hscrollbar_policy=Gtk.PolicyType.NEVER)
        sw.set_child(side)
        sw.set_size_request(380, -1)
        paned.set_end_child(sw)
        paned.set_position(1500 - 400)

        self.toasts = Adw.ToastOverlay()
        self.toasts.set_child(paned)
        tv = Adw.ToolbarView()
        tv.add_top_bar(hb)
        tv.set_content(self.toasts)
        self.set_content(tv)
        self.connect("close-request", self.on_close)

        start = os.environ.get("AYX_SELFTEST") and os.environ.get("AYX_URL") or self.conf.get("last_url") or HOME_URL
        self.web.load_uri(start)
        if os.environ.get("AYX_SELFTEST"):
            GLib.timeout_add_seconds(int(os.environ.get("AYX_SELFTEST_WAIT", "90")), self.selftest_shot)

    # ── 浏览器事件 ──
    def on_addr(self, e):
        t = e.get_text().strip()
        if not t:
            return
        if "://" not in t:
            t = "https://" + t
        self.web.load_uri(t)

    def on_uri(self, *_):
        u = self.web.get_uri() or ""
        if not self.addr.has_focus():
            self.addr.set_text(u)
        if self.cur and self.cur["page"] != u:
            self.cur = None
            self.show_cur()
        if "/play/" in u:
            self.conf["last_url"] = u

    def on_progress(self, *_):
        p = self.web.get_estimated_load_progress()
        self.loadbar.set_visible(0 < p < 1)
        self.loadbar.set_fraction(p)

    def on_new_window(self, web, action):
        # 不开新窗口；站内链接在当前页打开，广告弹窗直接忽略
        u = action.get_request().get_uri() or ""
        if "kubb.tv" in u:
            web.load_uri(u)
        return None

    def on_message(self, ucm, val):
        try:
            m = json.loads(val.to_string())
        except Exception:  # noqa: BLE001
            return
        if os.environ.get("AYX_DEBUG"):
            with open(os.path.join(CACHE, "debug.jsonl"), "a") as f:
                f.write(json.dumps(m, ensure_ascii=False) + "\n")
        if m.get("t") == "ts":
            self.ts_extra[m["page"].split("?")[0]] = hlsdl.token_params(m["url"])
            return
        if m.get("t") != "play" or not m.get("body"):
            return
        try:
            pj = json.loads(m["body"])
            m3u8, _ = hlsdl.pick_stream(pj)
        except Exception as e:  # noqa: BLE001
            self.cur = None
            self.v_title.set_label(clean_title(m.get("title") or ""))
            self.v_info.set_label(f"这个视频暂时不能下载：{e}")
            self.btn_dl.set_sensitive(False)
            return
        self.cur = dict(page=m["page"], url=m["url"], json=pj, title=clean_title(m.get("title") or ""),
                        m3u8=m3u8, extra=hlsdl.token_params(m["url"]), pl=None)
        self.show_cur()
        cur = self.cur

        def probe():
            try:
                cur["pl"] = hlsdl.load_playlist(cur["m3u8"])
            except Exception as e:  # noqa: BLE001
                cur["err"] = str(e)
            GLib.idle_add(self.show_cur)
        import threading
        threading.Thread(target=probe, daemon=True).start()
        # 网页标题可能稍后才更新成影片名
        GLib.timeout_add(1500, self.refresh_title)

    def refresh_title(self):
        if not self.cur:
            return False
        cur = self.cur

        def done(web, res):
            try:
                t = web.evaluate_javascript_finish(res).to_string()
            except Exception:  # noqa: BLE001
                return
            if t and cur is self.cur:
                cur["title"] = page_title(t)
                cur["title_ok"] = True
                try:
                    eps = json.loads(t).get("eps") or []
                except Exception:  # noqa: BLE001
                    eps = []
                # 去重，保持顺序
                seen, self.episodes = set(), []
                for u, n in eps:
                    if u not in seen:
                        seen.add(u)
                        self.episodes.append((u, n))
                self.show_cur()
        js = """(function(){
          var h = document.querySelector('.video-title, .title h1, h1, .player-title');
          var ep = document.querySelector('.media-button.active, .playlist .active, .episode.active, li.active a');
          var eps = Array.prototype.map.call(document.querySelectorAll('a.media-button[href*="/play/"]'),
                     function (a) { return [a.href, a.innerText.trim()]; });
          return JSON.stringify({doc: document.title, h: h ? h.innerText : '', ep: ep ? ep.innerText : '', eps: eps});
        })()"""
        self.web.evaluate_javascript(js, -1, None, None, None, done)
        return False

    def show_cur(self):
        c = self.cur
        if not c:
            self.v_title.set_label("还没有识别到视频")
            self.v_info.set_label("在左边打开任意影片或剧集的播放页，我会自动识别。")
            self.btn_dl.set_sensitive(False)
            return False
        self.v_title.set_label(c["title"])
        if c.get("pl"):
            pl = c["pl"]
            self.v_info.set_label(f"时长 {hlsdl.fmt_dur(pl.duration)} · {len(pl.segments)} 个分片"
                                  + (" · 加密" if pl.key_lines else ""))
            self.btn_dl.set_sensitive(True)
        elif c.get("err"):
            self.v_info.set_label("读取播放列表失败：" + c["err"])
            self.btn_dl.set_sensitive(False)
        else:
            self.v_info.set_label("正在读取播放列表…")
            self.btn_dl.set_sensitive(False)
        n = len(self.episodes)
        self.btn_all.set_visible(n > 1)
        self.btn_all.set_label(f"下载全部 {n} 集")
        if self.batch_timer and c.get("pl") and c.get("title_ok"):   # 批量下载：这一集识别好了
            self.on_download(None)
            GLib.source_remove(self.batch_timer)
            self.batch_timer = 0
            GLib.timeout_add(800, self.batch_next)
        elif os.environ.get("AYX_SELFTEST") and c.get("pl") and c.get("title_ok") and not self.jobs:
            if os.environ.get("AYX_SELFTEST_ALL") and n > 1:
                self.on_download_all(None)
            else:
                self.on_download(None)
        return False

    # ── 下载 ──
    def on_download_all(self, _b):
        have = {getattr(j, "page", None) for j in self.jobs if j.state != "失败" and j.state != "已取消"}
        self.batch = [(u, n) for u, n in self.episodes if u not in have]
        limit = os.environ.get("AYX_SELFTEST_ALL")
        if limit:
            self.batch = self.batch[: int(limit)]
        if not self.batch:
            self.toasts.add_toast(Adw.Toast(title="这部剧的所有集都已经在下载列表里了", timeout=3))
            return
        self.web.set_is_muted(True)
        self.btn_all.set_sensitive(False)
        self.batch_total = len(self.batch)
        self.batch_next()

    def batch_next(self):
        if not self.batch:
            self.batch_lbl.set_visible(False)
            self.btn_all.set_sensitive(True)
            self.web.set_is_muted(False)
            self.toasts.add_toast(Adw.Toast(title="所有剧集都已加入下载列表", timeout=3))
            return False
        u, n = self.batch.pop(0)
        self.batch_lbl.set_label(f"正在逐集识别：第 {self.batch_total - len(self.batch)}/{self.batch_total} 集（{n}）")
        self.batch_lbl.set_visible(True)
        self.cur = None
        self.batch_timer = GLib.timeout_add_seconds(40, self.batch_timeout, n)
        self.web.load_uri(u)
        return False

    def batch_timeout(self, n):
        self.batch_timer = 0
        self.toasts.add_toast(Adw.Toast(title=f"{n} 识别超时，已跳过", timeout=3))
        self.batch_next()
        return False

    def on_download(self, _b):
        c = self.cur
        if not c:
            return
        for j in self.jobs:
            if getattr(j, "page", None) == c["page"] and j.state in ("等待中", "下载中", "合并中"):
                self.toasts.add_toast(Adw.Toast(title="这个视频已经在下载了", timeout=2))
                return
        page = c["page"].split("?")[0]
        extra = self.ts_extra.get(page) or c["extra"]
        limit = int(os.environ["AYX_SELFTEST_SEGS"]) if os.environ.get("AYX_SELFTEST_SEGS") else None
        job = hlsdl.Job(c["title"], c["m3u8"], extra, self.out_dir(), os.path.join(CACHE, "work"),
                        threads=8, progress=lambda j: GLib.idle_add(self.on_job, j), limit=limit)
        job.page = c["page"]
        self.jobs.append(job)
        row = JobRow(job)
        job.row = row
        self.list.append(row)
        self.pump()
        if not self.batch_timer:
            self.toasts.add_toast(Adw.Toast(title=f"已加入下载：{c['title']}", timeout=2))

    def pump(self):
        """同时最多下 2 个，其余排队。"""
        running = sum(1 for j in self.jobs if j.state in ("下载中", "合并中") or (j.thread and j.state == "等待中"))
        for j in self.jobs:
            if running >= 2:
                break
            if j.state == "等待中" and not j.thread:
                j.start()
                running += 1

    def on_job(self, job):
        job.row.update()
        if job.state in ("完成", "失败", "已取消"):
            self.pump()
        if job.state == "完成" and not getattr(job, "_told", False):
            job._told = True
            self.toasts.add_toast(Adw.Toast(title=f"下载完成：{job.title}", timeout=4))
        return False

    # ── 文件夹 / 关于 ──
    def out_dir(self):
        return self.conf.get("out_dir") or DEFAULT_OUT

    def update_dir_label(self):
        self.dir_lbl.set_label("保存到：" + self.out_dir().replace(os.path.expanduser("~"), "~"))

    def choose_dir(self, *_):
        d = Gtk.FileDialog(title="选择下载文件夹")
        os.makedirs(self.out_dir(), exist_ok=True)
        d.set_initial_folder(Gio.File.new_for_path(self.out_dir()))

        def done(dlg, res):
            try:
                f = dlg.select_folder_finish(res)
            except GLib.Error:
                return
            self.conf["out_dir"] = f.get_path()
            save_conf(self.conf)
            self.update_dir_label()
        d.select_folder(self, None, done)

    def open_dir(self, *_):
        os.makedirs(self.out_dir(), exist_ok=True)
        Gtk.FileLauncher.new(Gio.File.new_for_path(self.out_dir())).launch(self, None, None, None)

    def about(self, *_):
        a = Adw.AboutDialog(application_name="爱壹夏", application_icon=APP_ID, version=VERSION,
                            comments="浏览爱壹帆（kubb.tv），把正在看的影片下载成 MP4。仅供个人离线观看。",
                            developer_name="pepsi")
        a.present(self)

    def on_close(self, *_):
        save_conf(self.conf)
        running = [j for j in self.jobs if j.state in ("下载中", "合并中", "等待中")]
        for j in running:
            j.stop()
        return False

    # ── 自测：等一会儿后截图，打印状态并退出 ──
    def selftest_shot(self):
        jobs = [j for j in self.jobs if j.state not in ("完成", "失败", "已取消")]
        if jobs and getattr(self, "_waited", 0) < 60:
            self._waited = getattr(self, "_waited", 0) + 1
            GLib.timeout_add_seconds(5, self.selftest_shot)
            return False
        path = os.environ["AYX_SELFTEST"]
        try:
            p = Gtk.WidgetPaintable.new(self)
            snap = Gtk.Snapshot()
            p.snapshot(snap, self.get_width(), self.get_height())
            tex = self.get_native().get_renderer().render_texture(snap.to_node(), None)
            tex.save_to_png(path)
            print("screenshot", path, flush=True)
        except Exception as e:  # noqa: BLE001
            print("screenshot failed:", e, flush=True)
        print("cur:", self.cur and (self.cur["title"], self.cur["m3u8"][:80]), flush=True)
        for j in self.jobs:
            print("job:", j.state, j.done, j.total, j.output, j.error, flush=True)
        self.get_application().quit()
        return False


def page_title(js_result):
    try:
        d = json.loads(js_result)
    except Exception:  # noqa: BLE001
        return clean_title(js_result)
    t = clean_title(d.get("doc") or "") or (d.get("h") or "").strip()
    ep = (d.get("ep") or "").strip().replace("\n", " ")
    if ep and len(ep) <= 12 and ep not in t:
        t = f"{t} {ep}"
    return t


class App(Adw.Application):
    def __init__(self):
        flags = Gio.ApplicationFlags.NON_UNIQUE if os.environ.get("AYX_SELFTEST") else Gio.ApplicationFlags.DEFAULT_FLAGS
        super().__init__(application_id=APP_ID, flags=flags)

    def do_startup(self):
        Adw.Application.do_startup(self)
        os.makedirs(CACHE, exist_ok=True)
        prov = Gtk.CssProvider()
        prov.load_from_string(CSS)
        Gtk.StyleContext.add_provider_for_display(Gdk.Display.get_default(), prov,
                                                  Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

    def do_activate(self):
        w = self.get_active_window() or Window(self)
        w.present()


if __name__ == "__main__":
    sys.exit(App().run([sys.argv[0]]))
