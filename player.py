"""爱壹夏 · 自带播放器：GStreamer playbin3 + gtk4paintablesink。
支持本地 MP4 和边下边播（本机 HLS），记住播放进度，连续播放下一集，全屏与快捷键。"""
import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
gi.require_version("Gst", "1.0")
from gi.repository import Adw, Gdk, GLib, Gst, Gtk  # noqa: E402

import hlsdl  # noqa: E402

Gst.init(None)

SPEEDS = [1.0, 1.5, 2.0, 3.0, 4.0]


def speed_label(r):
    return f"{r:g}×"

CSS = """
.player { background: black; }
.player-bar { background: linear-gradient(to top, rgba(0,0,0,.85), rgba(0,0,0,0)); color: white; padding: 18px 16px 10px; }
.player-top { background: linear-gradient(to bottom, rgba(0,0,0,.75), rgba(0,0,0,0)); color: white; padding: 10px 14px 24px; }
.player-bar button, .player-top button { color: white; }
.player-time { font-feature-settings: "tnum"; color: white; }
.player-osd { background: rgba(0,0,0,.6); color: white; border-radius: 12px; padding: 10px 18px; font-size: 13pt; }
"""


class PlayerWindow(Adw.Window):
    """items: [dict(title, uri, key)]；key 用来记播放进度。
    store: 有 get_pos(key) / set_pos(key, 秒) / settings 的对象。on_close(item) 在切换或关闭时回调。"""

    def __init__(self, parent, items, index, store, on_close=None):
        super().__init__(title="爱壹夏 播放器", default_width=1180, default_height=700,
                         transient_for=None, css_classes=["player"])
        self.items, self.index, self.store, self.on_close_cb = items, index, store, on_close
        self.duration = 0
        self.dragging = False
        self.hide_id = 0
        self.osd_id = 0
        self.resume_to = 0

        self.sink = Gst.ElementFactory.make("gtk4paintablesink")
        self.pic = Gtk.Picture(paintable=self.sink.props.paintable, content_fit=Gtk.ContentFit.CONTAIN,
                               hexpand=True, vexpand=True)
        self.pb = Gst.ElementFactory.make("playbin3") or Gst.ElementFactory.make("playbin")
        self.pb.set_property("video-sink", self.sink)
        # 倍速时保持音调不变（不然人声会变尖）
        st = Gst.ElementFactory.make("scaletempo")
        if st:
            self.pb.set_property("audio-filter", st)
        self.rate = float(store.settings.get("speed", 1.0))
        if self.rate not in SPEEDS:
            self.rate = 1.0
        self.need_rate = False
        bus = self.pb.get_bus()
        bus.add_signal_watch()
        bus.connect("message::eos", self.on_eos)
        bus.connect("message::error", self.on_error)
        bus.connect("message::buffering", self.on_buffering)
        bus.connect("message::async-done", self.on_ready)

        ov = Gtk.Overlay()
        ov.set_child(self.pic)
        # 顶部：标题 + 关闭
        top = Gtk.Box(spacing=8, css_classes=["player-top"], valign=Gtk.Align.START)
        self.lbl_title = Gtk.Label(xalign=0, hexpand=True, ellipsize=3, css_classes=["title-3"])
        top.append(self.lbl_title)
        b = Gtk.Button(icon_name="window-close-symbolic", css_classes=["flat", "circular"], tooltip_text="关闭（Esc）")
        b.connect("clicked", lambda *_: self.close())
        top.append(b)
        self.rv_top = Gtk.Revealer(child=top, valign=Gtk.Align.START, reveal_child=True,
                                   transition_type=Gtk.RevealerTransitionType.CROSSFADE)
        ov.add_overlay(self.rv_top)
        # 底部控制条
        bar = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, css_classes=["player-bar"])
        self.scale = Gtk.Scale(orientation=Gtk.Orientation.HORIZONTAL, draw_value=False, hexpand=True)
        self.scale.set_range(0, 1)
        self.scale.connect("change-value", self.on_seek_drag)
        bar.append(self.scale)
        row = Gtk.Box(spacing=4)
        self.btn_prev = Gtk.Button(icon_name="media-skip-backward-symbolic", css_classes=["flat", "circular"],
                                   tooltip_text="上一集（P）")
        self.btn_prev.connect("clicked", lambda *_: self.go(self.index - 1))
        self.btn_play = Gtk.Button(icon_name="media-playback-pause-symbolic", css_classes=["flat", "circular"],
                                   tooltip_text="播放 / 暂停（空格）")
        self.btn_play.connect("clicked", lambda *_: self.toggle())
        self.btn_next = Gtk.Button(icon_name="media-skip-forward-symbolic", css_classes=["flat", "circular"],
                                   tooltip_text="下一集（N）")
        self.btn_next.connect("clicked", lambda *_: self.go(self.index + 1))
        for w in (self.btn_prev, self.btn_play, self.btn_next):
            row.append(w)
        self.lbl_time = Gtk.Label(label="00:00 / 00:00", css_classes=["player-time", "caption"], margin_start=8)
        row.append(self.lbl_time)
        row.append(Gtk.Box(hexpand=True))
        self.spin = Gtk.Spinner(visible=False)
        row.append(self.spin)
        # 倍速按钮：点开选 1× / 1.5× / 2× / 3× / 4×
        self.btn_speed = Gtk.MenuButton(label=speed_label(self.rate), css_classes=["flat"],
                                        tooltip_text="倍速播放（[ 减速，] 加速）", direction=Gtk.ArrowType.UP)
        pop = Gtk.Popover()
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        self.speed_btns = {}
        first = None
        for r in SPEEDS:
            b = Gtk.ToggleButton(label=speed_label(r), css_classes=["flat"], group=first, active=(r == self.rate))
            first = first or b
            b.connect("toggled", lambda btn, r=r: btn.get_active() and (pop.popdown(), self.set_rate(r)))
            self.speed_btns[r] = b
            box.append(b)
        pop.set_child(box)
        self.btn_speed.set_popover(pop)
        row.append(self.btn_speed)
        self.btn_mute = Gtk.Button(icon_name="audio-volume-high-symbolic", css_classes=["flat", "circular"],
                                   tooltip_text="静音（M）")
        self.btn_mute.connect("clicked", lambda *_: self.set_mute(not self.pb.get_property("mute")))
        row.append(self.btn_mute)
        self.vol = Gtk.Scale(orientation=Gtk.Orientation.HORIZONTAL, draw_value=False, width_request=110)
        self.vol.set_range(0, 1)
        self.vol.set_value(store.settings.get("volume", 0.8))
        self.vol.connect("value-changed", lambda s: self.set_volume(s.get_value()))
        row.append(self.vol)
        self.btn_full = Gtk.Button(icon_name="view-fullscreen-symbolic", css_classes=["flat", "circular"],
                                   tooltip_text="全屏（F）")
        self.btn_full.connect("clicked", lambda *_: self.toggle_full())
        row.append(self.btn_full)
        bar.append(row)
        self.rv_bar = Gtk.Revealer(child=bar, valign=Gtk.Align.END, reveal_child=True,
                                   transition_type=Gtk.RevealerTransitionType.CROSSFADE)
        ov.add_overlay(self.rv_bar)
        # 屏幕中间的提示（快进、音量、缓冲）
        self.osd = Gtk.Label(css_classes=["player-osd"], halign=Gtk.Align.CENTER, valign=Gtk.Align.CENTER,
                             visible=False, can_target=False)
        ov.add_overlay(self.osd)
        self.set_content(ov)

        # 鼠标 / 键盘
        mo = Gtk.EventControllerMotion()
        mo.connect("motion", self.on_motion)
        ov.add_controller(mo)
        click = Gtk.GestureClick()
        click.connect("pressed", self.on_click)
        self.pic.add_controller(click)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self.on_key)
        self.add_controller(keys)
        self.connect("close-request", self.on_close)
        self.connect("notify::fullscreened", lambda *_: self.btn_full.set_icon_name(
            "view-restore-symbolic" if self.is_fullscreen() else "view-fullscreen-symbolic"))

        self.set_volume(self.vol.get_value())
        self.timer = GLib.timeout_add(400, self.tick)
        self.load()

    # ── 播放控制 ──
    def load(self):
        it = self.items[self.index]
        self.lbl_title.set_label(it["title"])
        self.set_title(it["title"])
        self.btn_prev.set_sensitive(self.index > 0)
        self.btn_next.set_sensitive(self.index < len(self.items) - 1)
        self.pb.set_state(Gst.State.NULL)
        self.duration = 0
        self.pb.set_property("uri", it["uri"])
        self.resume_to = self.store.get_pos(it["key"]) if self.store.settings.get("remember_pos", True) else 0
        self.need_rate = self.rate != 1.0
        self.pb.set_state(Gst.State.PLAYING)
        self.btn_play.set_icon_name("media-playback-pause-symbolic")
        self.show_controls()

    def on_ready(self, *_):
        # 每次打开一个视频后第一次就绪时：接着上次的进度，并套用当前倍速（之后的 async-done 是拖动引起的，不处理）
        if self.resume_to > 5:
            t, self.resume_to = self.resume_to, 0
            self.need_rate = False
            self._seek_at(t)
            self.flash(f"从 {hlsdl.fmt_dur(t)} 继续播放" + (f" · {speed_label(self.rate)}" if self.rate != 1 else ""))
        elif self.need_rate:
            self.need_rate = False
            self._seek_at(self.position(), accurate=True)

    def _seek_at(self, sec, accurate=False):
        """带上当前倍速的跳转（普通的 seek_simple 会把速度重置成 1 倍）。"""
        flags = Gst.SeekFlags.FLUSH | (Gst.SeekFlags.ACCURATE if accurate else Gst.SeekFlags.KEY_UNIT)
        self.pb.seek(self.rate, Gst.Format.TIME, flags, Gst.SeekType.SET, int(max(sec, 0) * Gst.SECOND),
                     Gst.SeekType.NONE, -1)

    def set_rate(self, r):
        if r == self.rate:
            return
        self.rate = r
        self.store.settings["speed"] = r
        self.btn_speed.set_label(speed_label(r))
        if not self.speed_btns[r].get_active():
            self.speed_btns[r].set_active(True)
        self._seek_at(self.position(), accurate=True)
        self.flash(f"{speed_label(r)} 倍速播放" if r != 1 else "正常速度")

    def step_rate(self, d):
        i = SPEEDS.index(self.rate) + d
        if 0 <= i < len(SPEEDS):
            self.set_rate(SPEEDS[i])

    def go(self, i):
        if 0 <= i < len(self.items) and i != self.index:
            self.save_pos()
            if self.on_close_cb:
                self.on_close_cb(self.items[self.index])
            self.index = i
            self.load()

    def toggle(self):
        _, st, _ = self.pb.get_state(0)
        if st == Gst.State.PLAYING:
            self.pb.set_state(Gst.State.PAUSED)
            self.btn_play.set_icon_name("media-playback-start-symbolic")
            self.show_controls(stay=True)
        else:
            self.pb.set_state(Gst.State.PLAYING)
            self.btn_play.set_icon_name("media-playback-pause-symbolic")
            self.show_controls()

    def position(self):
        ok, pos = self.pb.query_position(Gst.Format.TIME)
        return pos / Gst.SECOND if ok else 0

    def seek(self, sec):
        if self.duration:
            sec = max(0, min(sec, self.duration - 1))
        self._seek_at(sec)

    def set_volume(self, v):
        self.pb.set_property("volume", v ** 3)          # 听感上线性
        self.store.settings["volume"] = v
        if v > 0 and self.pb.get_property("mute"):
            self.set_mute(False)
        self._vol_icon()

    def set_mute(self, m):
        self.pb.set_property("mute", m)
        self._vol_icon()

    def _vol_icon(self):
        v = self.vol.get_value()
        name = "audio-volume-muted-symbolic" if self.pb.get_property("mute") or v == 0 else \
            "audio-volume-low-symbolic" if v < .34 else "audio-volume-medium-symbolic" if v < .67 else \
            "audio-volume-high-symbolic"
        self.btn_mute.set_icon_name(name)

    def toggle_full(self):
        if self.is_fullscreen():
            self.unfullscreen()
        else:
            self.fullscreen()

    def tick(self):
        if not self.duration:
            ok, d = self.pb.query_duration(Gst.Format.TIME)
            if ok and d > 0:
                self.duration = d / Gst.SECOND
                self.scale.set_range(0, self.duration)
        pos = self.position()
        if not self.dragging and self.duration:
            self.scale.set_value(pos)
        self.lbl_time.set_label(f"{hlsdl.fmt_dur(pos)} / {hlsdl.fmt_dur(self.duration)}")
        return True

    def on_seek_drag(self, scale, scroll, value):
        self.dragging = True
        self.lbl_time.set_label(f"{hlsdl.fmt_dur(value)} / {hlsdl.fmt_dur(self.duration)}")
        if getattr(self, "_seek_id", 0):
            GLib.source_remove(self._seek_id)

        def do():
            self._seek_id = 0
            self.dragging = False
            self.seek(value)
            return False
        self._seek_id = GLib.timeout_add(180, do)
        return False

    # ── 事件 ──
    def on_eos(self, *_):
        self.save_pos(finished=True)
        if self.index < len(self.items) - 1 and self.store.settings.get("auto_next", True):
            self.flash("播放下一集")
            self.go(self.index + 1)
        else:
            self.pb.set_state(Gst.State.PAUSED)
            self.btn_play.set_icon_name("media-playback-start-symbolic")
            self.show_controls(stay=True)

    def on_error(self, bus, msg):
        err, dbg = msg.parse_error()
        self.flash("播放出错：" + (err.message if err else "未知错误"), 6000)

    def on_buffering(self, bus, msg):
        pct = msg.parse_buffering()
        busy = pct < 100
        self.spin.set_visible(busy)
        self.spin.set_spinning(busy)

    def on_motion(self, ctl, x, y):
        if getattr(self, "_last_xy", None) != (int(x), int(y)):
            self._last_xy = (int(x), int(y))
            self.show_controls()

    def show_controls(self, stay=False):
        self.rv_bar.set_reveal_child(True)
        self.rv_top.set_reveal_child(True)
        self.set_cursor(None)
        if self.hide_id:
            GLib.source_remove(self.hide_id)
            self.hide_id = 0
        if not stay:
            self.hide_id = GLib.timeout_add(2800, self.hide_controls)

    def hide_controls(self):
        self.hide_id = 0
        _, st, _ = self.pb.get_state(0)
        if st == Gst.State.PLAYING and not self.dragging:
            self.rv_bar.set_reveal_child(False)
            self.rv_top.set_reveal_child(False)
            self.set_cursor(Gdk.Cursor.new_from_name("none"))
        return False

    def on_click(self, g, n, x, y):
        # 单击暂停 / 继续，双击全屏：单击稍等一下，看是不是双击
        if getattr(self, "_click_id", 0):
            GLib.source_remove(self._click_id)
            self._click_id = 0
        if n == 2:
            self.toggle_full()
        elif n == 1:
            def single():
                self._click_id = 0
                self.toggle()
                return False
            self._click_id = GLib.timeout_add(260, single)

    def on_key(self, ctl, keyval, code, state):
        k = Gdk.keyval_name(keyval) or ""
        if k == "space":
            self.toggle()
        elif k in ("Left", "Right"):
            step = 30 if state & Gdk.ModifierType.SHIFT_MASK else 10
            t = self.position() + (step if k == "Right" else -step)
            self.seek(t)
            self.flash(("快进 " if k == "Right" else "后退 ") + f"{step} 秒 · {hlsdl.fmt_dur(max(t, 0))}")
        elif k in ("Up", "Down"):
            v = min(1, max(0, self.vol.get_value() + (0.05 if k == "Up" else -0.05)))
            self.vol.set_value(v)
            self.flash(f"音量 {int(v * 100)}%")
        elif k in ("f", "F", "F11"):
            self.toggle_full()
        elif k == "Escape":
            if self.is_fullscreen():
                self.unfullscreen()
            else:
                self.close()
        elif k in ("m", "M"):
            self.set_mute(not self.pb.get_property("mute"))
        elif k in ("n", "N"):
            self.go(self.index + 1)
        elif k == "bracketright":
            self.step_rate(1)
        elif k == "bracketleft":
            self.step_rate(-1)
        elif k in ("p", "P"):
            self.go(self.index - 1)
        else:
            return False
        self.show_controls()
        return True

    def flash(self, text, ms=1400):
        self.osd.set_label(text)
        self.osd.set_visible(True)
        if self.osd_id:
            GLib.source_remove(self.osd_id)

        def hide():
            self.osd_id = 0
            self.osd.set_visible(False)
            return False
        self.osd_id = GLib.timeout_add(ms, hide)

    def save_pos(self, finished=False):
        it = self.items[self.index]
        pos = self.position()
        if finished or (self.duration and pos > self.duration - 20):
            pos = 0
        self.store.set_pos(it["key"], pos)

    def on_close(self, *_):
        self.save_pos()
        GLib.source_remove(self.timer)
        self.pb.set_state(Gst.State.NULL)
        if self.on_close_cb:
            self.on_close_cb(self.items[self.index])
        return False


def install_css():
    prov = Gtk.CssProvider()
    prov.load_from_string(CSS)
    Gtk.StyleContext.add_provider_for_display(Gdk.Display.get_default(), prov,
                                              Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
