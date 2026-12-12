"""爱壹夏 · 下载核心：解析播放数据、识别广告分片、并行下载（可暂停 / 续传 / 边下边播优先）、ffmpeg 合并。
不依赖 GTK，可单独测试。"""
import json
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from collections import Counter

UA = ("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/605.1.15 "
      "(KHTML, like Gecko) Version/18.0 Safari/605.1.15")
HEADERS = {"User-Agent": UA, "Referer": "https://www.kubb.tv/", "Origin": "https://www.kubb.tv"}


class Cancelled(Exception):
    pass


def http_get(url, timeout=30, tries=5, cancel=None):
    last = None
    for i in range(tries):
        if cancel is not None and cancel.is_set():
            raise Cancelled()
        try:
            req = urllib.request.Request(url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                if cancel is None:
                    return r.read()
                buf = bytearray()
                while True:                     # 分块读，暂停时能马上停下
                    if cancel.is_set():
                        raise Cancelled()
                    chunk = r.read(65536)
                    if not chunk:
                        return bytes(buf)
                    buf += chunk
        except Cancelled:
            raise
        except Exception as e:  # noqa: BLE001
            last = e
            if cancel is not None:
                if cancel.wait(min(1 + i * 2, 8)):
                    raise Cancelled()
            else:
                time.sleep(min(1 + i * 2, 8))
    raise last


# ─────────────── 播放接口 ───────────────
def parse_play(play_json):
    """/v3/video/play 的返回 → dict(m3u8, preroll=[片头广告 mp4], intro=(片头秒, 片尾秒))。"""
    data = play_json.get("data") or {}
    info = data.get("info") or []
    if not info:
        raise ValueError(data.get("msg") or "播放接口没有返回视频信息（可能需要 VIP 或已下架）")
    i0 = info[0] or {}
    paths = i0.get("flvPathList") or []
    hls = [p for p in paths if p.get("isHls") and p.get("result")]
    if not hls:
        raise ValueError("没有找到正片地址（可能是 VIP 专享）")
    pre = [p["result"] for p in paths if not p.get("isHls") and p.get("result") and (p.get("duration") or 0) > 0]
    return dict(m3u8=hls[-1]["result"], preroll=pre, quality=i0.get("mediaTitle") or "")


def token_params(url):
    """CDN 要求分片地址带上 vv / pub（取自播放接口地址），否则直接断开连接。"""
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    return {k: q[k][0] for k in ("vv", "pub") if q.get(k)}


def add_params(url, extra):
    if not extra:
        return url
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    add = {k: v for k, v in extra.items() if k not in q}
    if not add:
        return url
    return url + ("&" if "?" in url else "?") + urllib.parse.urlencode(add)


# ─────────────── m3u8 ───────────────
class Playlist:
    def __init__(self, url):
        self.url = url
        self.segments, self.durations, self.groups = [], [], []   # groups[i] = 第几段（EXT-X-DISCONTINUITY 分隔）
        self.keys = {}          # 分片序号 → (EXT-X-KEY 原文, 绝对 key 地址)
        self.ads = []           # [(起, 止(不含), 'start'|'mid'|'end')]

    @property
    def duration(self):
        return sum(self.durations)

    def selected(self, skip_start=True, skip_mid=True):
        drop = set()
        for a, b, pos in self.ads:
            if (pos == "start" and skip_start) or (pos in ("mid", "end") and skip_mid):
                drop.update(range(a, b))
        return [i for i in range(len(self.segments)) if i not in drop]

    def ad_seconds(self, pos_kinds):
        return sum(sum(self.durations[a:b]) for a, b, p in self.ads if p in pos_kinds)


def _dir_of(u):
    p = urllib.parse.urlsplit(u)
    return p.netloc + p.path.rsplit("/", 1)[0]


def _name_pattern(u):
    name = urllib.parse.urlsplit(u).path.rsplit("/", 1)[-1]
    return re.sub(r"\d+", "#", name)


def detect_ads(pl):
    """片中插播广告的常见特征：被 EXT-X-DISCONTINUITY 隔开的一小段（< 3 分钟），
    而且分片所在目录或文件名规律跟正片不同。"""
    n = len(pl.segments)
    if n == 0:
        return
    dur_by_dir = Counter()
    for u, d in zip(pl.segments, pl.durations):
        dur_by_dir[_dir_of(u)] += d
    main_dir = dur_by_dir.most_common(1)[0][0]
    pat = Counter(_name_pattern(u) for u in pl.segments).most_common(1)[0][0]
    runs, start = [], 0
    for i in range(1, n + 1):
        if i == n or pl.groups[i] != pl.groups[start]:
            runs.append((start, i))
            start = i
    multi = len(runs) > 1
    for a, b in runs:
        seg = pl.segments[a:b]
        dur = sum(pl.durations[a:b])
        foreign = all(_dir_of(u) != main_dir for u in seg) or all(_name_pattern(u) != pat for u in seg)
        if foreign and dur < 180 and (multi or b - a < n):
            pos = "start" if a == 0 else ("end" if b == n else "mid")
            pl.ads.append((a, b, pos))


def load_playlist(url, cancel=None, extra=None):
    text = http_get(add_params(url, extra) if extra and "vv=" not in url else url,
                    cancel=cancel).decode("utf-8", "replace")
    if "#EXT-X-STREAM-INF" in text:            # 主列表：挑码率最高的
        best, best_bw, lines = None, -1, text.splitlines()
        for i, ln in enumerate(lines):
            if ln.startswith("#EXT-X-STREAM-INF"):
                m = re.search(r"BANDWIDTH=(\d+)", ln)
                bw = int(m.group(1)) if m else 0
                nxt = next((x for x in lines[i + 1:] if x.strip() and not x.startswith("#")), None)
                if nxt and bw > best_bw:
                    best, best_bw = urllib.parse.urljoin(url, nxt.strip()), bw
        if not best:
            raise ValueError("主播放列表里没有可用的清晰度")
        return load_playlist(best, cancel)
    pl, cur, grp, pending_key = Playlist(url), 0.0, 0, None
    for ln in text.splitlines():
        ln = ln.strip()
        if ln.startswith("#EXTINF:"):
            try:
                cur = float(ln[8:].split(",")[0])
            except ValueError:
                cur = 0.0
        elif ln.startswith("#EXT-X-DISCONTINUITY"):
            grp += 1
        elif ln.startswith("#EXT-X-KEY"):
            m = re.search(r'URI="([^"]+)"', ln)
            pending_key = (ln, urllib.parse.urljoin(url, m.group(1)) if m else None)
        elif ln and not ln.startswith("#"):
            if pending_key:
                pl.keys[len(pl.segments)] = pending_key
                pending_key = None
            pl.segments.append(urllib.parse.urljoin(url, ln))
            pl.durations.append(cur)
            pl.groups.append(grp)
    if not pl.segments:
        raise ValueError("播放列表是空的")
    detect_ads(pl)
    return pl


def fmt_dur(sec):
    sec = int(round(max(sec, 0)))
    if sec >= 3600:
        return f"{sec // 3600}:{sec % 3600 // 60:02d}:{sec % 60:02d}"
    return f"{sec // 60:02d}:{sec % 60:02d}"


def safe_name(title):
    t = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", title).strip(" .")
    return t[:120] or "视频"


def human_size(b):
    b = float(b)
    for u in ("B", "KB", "MB", "GB"):
        if b < 1024 or u == "GB":
            return f"{b:.0f} {u}" if u in ("B", "KB") else f"{b:.1f} {u}"
        b /= 1024


# ─────────────── 下载任务 ───────────────
ACTIVE = ("获取地址", "下载中", "合并中")


class Job:
    """一个视频（电影或一集）的下载。

    - 分片存在 work 目录里，暂停 / 重启后跳过已下好的分片（续传）
    - 播放器要某个分片时 request(i) 会把它和后面的分片提到最前面下载（边下边播）
    - progress(job) 在后台线程里被调用，界面自己转回主线程
    """

    def __init__(self, meta, out_path, work_dir, threads=8, skip_start=True, skip_mid=True,
                 progress=None, limit=None):
        self.meta = meta                      # 界面用的信息：title / key / ep_key / cover …
        self.out_path, self.work = out_path, work_dir
        self.threads, self.skip_start, self.skip_mid = threads, skip_start, skip_mid
        self.progress = progress or (lambda j: None)
        self.limit = limit                    # 自测：只下前 N 个分片
        self.state = "排队中"                  # 排队中/获取地址/下载中/合并中/完成/已暂停/失败
        self.error = ""
        self.play = None                      # parse_play() 的结果
        self.extra = {}
        self.pl = None
        self.order = []                       # 要下载的分片序号（已去掉广告）
        self.ready = set()
        self.total = self.bytes = 0
        self.speed = 0.0
        self.focus = 0
        self.cancel = threading.Event()
        self.cond = threading.Condition()
        self.thread = None
        self.viewers = 0                      # 正在边下边播的播放器数量；合并后等它们关掉再删分片
        self.removed_ads = 0.0

    # ── 控制 ──
    @property
    def done(self):
        return len(self.ready)

    def start(self, play_json, play_url):
        self.cancel = threading.Event()
        self.error = ""
        try:
            self.play = parse_play(play_json)
        except Exception as e:  # noqa: BLE001
            self.error = str(e)
            self._set("失败")
            return
        self.extra = token_params(play_url)
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def pause(self):
        self.cancel.set()
        with self.cond:
            self.cond.notify_all()

    def request(self, i, timeout=120):
        """播放器要第 i 个分片（按 self.order 的位置）。返回文件路径，或 None（超时 / 已停止）。"""
        path = self.seg_path(self.order[i]) if 0 <= i < len(self.order) else None
        if path is None:
            return None
        end = time.time() + timeout
        with self.cond:
            if self.order[i] not in self.ready:
                self.focus = i
            while self.order[i] not in self.ready:
                if self.state not in ACTIVE or time.time() > end:
                    return path if os.path.exists(path) else None
                self.cond.wait(1.0)
        return path

    def seg_path(self, idx):
        return os.path.join(self.work, f"{idx:05d}.ts")

    def _set(self, state):
        self.state = state
        with self.cond:
            self.cond.notify_all()
        self.progress(self)

    # ── 下载 ──
    def _run(self):
        try:
            self._set("下载中")
            self.pl = load_playlist(self.play["m3u8"], self.cancel)
            sel = self.pl.selected(self.skip_start, self.skip_mid)
            if self.limit:
                sel = sel[: self.limit]
            self.removed_ads = sum(self.pl.durations[i] for i in range(len(self.pl.segments))) - \
                sum(self.pl.durations[i] for i in self.pl.selected(self.skip_start, self.skip_mid))
            self.order = sel
            self.total = len(sel)
            os.makedirs(self.work, exist_ok=True)
            with open(os.path.join(self.work, "info.json"), "w") as f:
                json.dump(dict(m3u8=self.play["m3u8"], n=len(self.pl.segments)), f)
            self.ready = {i for i in sel if os.path.exists(self.seg_path(i))}
            self.bytes = sum(os.path.getsize(self.seg_path(i)) for i in self.ready)
            self.progress(self)
            # 加密分片的 key
            self.key_files = {}
            for idx, (line, kurl) in self.pl.keys.items():
                if kurl and kurl not in self.key_files:
                    kp = os.path.join(self.work, f"key{len(self.key_files)}.bin")
                    if not os.path.exists(kp):
                        data = http_get(add_params(kurl, self.extra), cancel=self.cancel)
                        with open(kp, "wb") as f:
                            f.write(data)
                    self.key_files[kurl] = kp
            self._t0, self._win = time.time(), []
            pos = {idx: p for p, idx in enumerate(sel)}
            self._pending = [i for i in sel if i not in self.ready]
            self._pos = pos
            self._inflight = set()
            errors = []
            workers = [threading.Thread(target=self._worker, args=(errors,), daemon=True)
                       for _ in range(max(1, self.threads))]
            for w in workers:
                w.start()
            for w in workers:
                w.join()
            if self.cancel.is_set():
                raise Cancelled()
            if errors:
                raise errors[0]
            self._set("合并中")
            self._merge()
            self._set("完成")
            self.cleanup()
        except Cancelled:
            self._set("已暂停")
        except Exception as e:  # noqa: BLE001
            msg = str(e) or e.__class__.__name__
            if "reset" in msg.lower() or "104" in msg or "403" in msg:
                msg = "服务器拒绝了连接（地址可能过期），点「继续」会重新获取地址"
            self.error = msg
            self._set("失败")

    def _next(self):
        with self.cond:
            if not self._pending:
                return None
            # 优先播放器正在等的位置之后的分片
            best = None
            for i in self._pending:
                if self._pos[i] >= self.focus:
                    if best is None or self._pos[i] < self._pos[best]:
                        best = i
            if best is None:
                best = min(self._pending, key=lambda i: self._pos[i])
            self._pending.remove(best)
            self._inflight.add(best)
            return best

    def _worker(self, errors):
        while not self.cancel.is_set():
            idx = self._next()
            if idx is None:
                return
            try:
                data = http_get(add_params(self.pl.segments[idx], self.extra), cancel=self.cancel)
            except Cancelled:
                return
            except Exception as e:  # noqa: BLE001
                errors.append(e)
                self.cancel.set()
                return
            tmp = self.seg_path(idx) + ".part"
            with open(tmp, "wb") as f:
                f.write(data)
            os.replace(tmp, self.seg_path(idx))
            with self.cond:
                self._inflight.discard(idx)
                self.ready.add(idx)
                self.bytes += len(data)
                now = time.time()
                self._win.append((now, len(data)))
                while self._win and now - self._win[0][0] > 6:
                    self._win.pop(0)
                span = max(now - self._win[0][0], 1.0) if len(self._win) > 1 else max(now - self._t0, 1.0)
                self.speed = sum(b for _, b in self._win) / span
                self.cond.notify_all()
            self.progress(self)

    def local_m3u8(self, uri_for=None, endlist=True, pre=()):
        """指向本地分片的播放列表。uri_for(位置, 分片序号) 给出每个分片的地址（默认本地文件路径）。
        pre = [(TS 路径, 秒)]：放在最前面的片头广告。"""
        top = max(list(self.pl.durations or [10]) + [d for _, d in pre])
        out = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-PLAYLIST-TYPE:VOD",
               f"#EXT-X-TARGETDURATION:{int(top) + 1}", "#EXT-X-MEDIA-SEQUENCE:0"]
        for path, d in pre:
            out += [f"#EXTINF:{d:.3f},", path, "#EXT-X-DISCONTINUITY"]
        prev = None
        for p, idx in enumerate(self.order):
            if prev is not None and (idx != prev + 1 or self.pl.groups[idx] != self.pl.groups[prev]):
                out.append("#EXT-X-DISCONTINUITY")
            if idx in self.pl.keys:
                line, kurl = self.pl.keys[idx]
                if kurl:
                    kp = self.key_files[kurl]
                    line = re.sub(r'URI="[^"]+"', f'URI="{kp if uri_for is None else uri_for(-1, kp)}"', line)
                out.append(line)
            out.append(f"#EXTINF:{self.pl.durations[idx]:.3f},")
            out.append(self.seg_path(idx) if uri_for is None else uri_for(p, idx))
            prev = idx
        if endlist:
            out.append("#EXT-X-ENDLIST")
        return "\n".join(out) + "\n"

    def _merge(self):
        pre = self._prep_preroll() if (not self.skip_start and self.play.get("preroll")) else []
        lp = os.path.join(self.work, "local.m3u8")
        with open(lp, "w") as f:
            f.write(self.local_m3u8(pre=pre))
        os.makedirs(os.path.dirname(self.out_path), exist_ok=True)
        tmp = self.out_path[:-4] + ".part.mp4"
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
               "-allowed_extensions", "ALL", "-protocol_whitelist", "file,crypto,data",
               "-i", lp, "-c", "copy", "-bsf:a", "aac_adtstoasc", "-movflags", "+faststart", tmp]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode != 0:
            raise RuntimeError("ffmpeg 合并失败：" + r.stderr.strip()[-300:])
        os.replace(tmp, self.out_path)

    def _prep_preroll(self):
        """「跳过开头广告」关闭时：把站点的贴片广告转成和正片同规格的 TS 分片，放在播放列表最前面。"""
        first = self.seg_path(self.order[0])
        pr = subprocess.run(["ffprobe", "-v", "error", "-show_entries",
                             "stream=codec_type,width,height,r_frame_rate,sample_rate,channels", "-of", "json", first],
                            capture_output=True, text=True)
        try:
            st = json.loads(pr.stdout)["streams"]
            v = next(x for x in st if x["codec_type"] == "video")
            a = next((x for x in st if x["codec_type"] == "audio"), {})
            w, h, fps = v["width"], v["height"], v["r_frame_rate"]
            ar, ac = str(a.get("sample_rate", 44100)), str(a.get("channels", 2))
        except Exception:  # noqa: BLE001
            return []
        out = []
        for k, url in enumerate(self.play["preroll"]):
            src = os.path.join(self.work, f"ad{k}.mp4")
            dst = os.path.join(self.work, f"ad{k}.ts")
            try:
                with open(src, "wb") as f:
                    f.write(http_get(url, cancel=self.cancel))
            except Exception:  # noqa: BLE001
                continue
            has_audio = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "a", "-show_entries",
                                        "stream=index", "-of", "csv=p=0", src],
                                       capture_output=True, text=True).stdout.strip() != ""
            cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", src]
            if has_audio:
                cmd += ["-map", "0:v:0", "-map", "0:a:0"]
            else:
                cmd += ["-f", "lavfi", "-i", f"anullsrc=r={ar}:cl=stereo", "-shortest", "-map", "0:v:0", "-map", "1:a:0"]
            vf = f"scale={w}:{h}:force_original_aspect_ratio=decrease,pad={w}:{h}:(ow-iw)/2:(oh-ih)/2,setsar=1"
            cmd += ["-vf", vf, "-r", fps, "-c:v", "libx264", "-preset", "veryfast", "-c:a", "aac",
                    "-ar", ar, "-ac", ac, "-f", "mpegts", dst]
            if subprocess.run(cmd, capture_output=True).returncode != 0:
                continue
            d = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", dst],
                               capture_output=True, text=True).stdout.strip()
            try:
                out.append((dst, float(d)))
            except ValueError:
                pass
        return out

    def cleanup(self, force=False):
        if self.state == "完成" and (self.viewers <= 0 or force):
            shutil.rmtree(self.work, ignore_errors=True)

    def discard(self):
        self.pause()
        shutil.rmtree(self.work, ignore_errors=True)
