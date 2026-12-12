"""爱壹夏 · 下载核心：解析 kubb.tv 播放接口返回的数据，把 HLS 分片并行下载后用 ffmpeg 合并成 MP4。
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
from concurrent.futures import ThreadPoolExecutor, as_completed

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
                return r.read()
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(min(1 + i * 2, 8))
    raise last


# ─────────────── 播放接口 ───────────────
def pick_stream(play_json):
    """从 /v3/video/play 的返回里挑正片：HLS 那一条（片头广告是单独的 mp4）。返回 (m3u8地址, 条目)。"""
    data = play_json.get("data") or {}
    info = data.get("info") or []
    if not info:
        raise ValueError("播放接口没有返回视频信息（可能需要 VIP 或已下架）")
    paths = (info[0] or {}).get("flvPathList") or []
    hls = [p for p in paths if p.get("isHls") and p.get("result")]
    if not hls:
        raise ValueError("没有找到 HLS 正片地址")
    return hls[-1]["result"], hls[-1]


def token_params(url):
    """播放器请求分片时会额外带上 vv / pub 两个参数（来自播放接口地址）。没有它们 CDN 会直接断开连接。"""
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
    out = {}
    for k in ("vv", "pub"):
        if q.get(k):
            out[k] = q[k][0]
    return out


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
    def __init__(self, url, segments, durations, key_lines):
        self.url = url
        self.segments = segments      # 分片绝对地址
        self.durations = durations
        self.key_lines = key_lines    # [(分片序号, '#EXT-X-KEY...' 原文, 绝对 key 地址或 None)]

    @property
    def duration(self):
        return sum(self.durations)


def load_playlist(url, cancel=None):
    text = http_get(url, cancel=cancel).decode("utf-8", "replace")
    if "#EXT-X-STREAM-INF" in text:            # 主列表：挑码率最高的
        best, best_bw, lines = None, -1, text.splitlines()
        for i, ln in enumerate(lines):
            if ln.startswith("#EXT-X-STREAM-INF"):
                m = re.search(r"BANDWIDTH=(\d+)", ln)
                bw = int(m.group(1)) if m else 0
                nxt = next((l for l in lines[i + 1:] if l.strip() and not l.startswith("#")), None)
                if nxt and bw > best_bw:
                    best, best_bw = urllib.parse.urljoin(url, nxt.strip()), bw
        if not best:
            raise ValueError("主播放列表里没有可用的清晰度")
        return load_playlist(best, cancel)
    segs, durs, keys, cur = [], [], [], 0.0
    for ln in text.splitlines():
        ln = ln.strip()
        if ln.startswith("#EXTINF:"):
            try:
                cur = float(ln[8:].split(",")[0])
            except ValueError:
                cur = 0.0
        elif ln.startswith("#EXT-X-KEY"):
            m = re.search(r'URI="([^"]+)"', ln)
            keys.append((len(segs), ln, urllib.parse.urljoin(url, m.group(1)) if m else None))
        elif ln and not ln.startswith("#"):
            segs.append(urllib.parse.urljoin(url, ln))
            durs.append(cur)
    if not segs:
        raise ValueError("播放列表是空的")
    return Playlist(url, segs, durs, keys)


def fmt_dur(sec):
    sec = int(round(sec))
    return f"{sec // 3600}:{sec % 3600 // 60:02d}:{sec % 60:02d}"


def safe_name(title):
    t = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", title).strip(" .")
    return t[:120] or "视频"


def unique_path(folder, name, ext=".mp4"):
    p = os.path.join(folder, name + ext)
    n = 2
    while os.path.exists(p):
        p = os.path.join(folder, f"{name} ({n}){ext}")
        n += 1
    return p


# ─────────────── 下载任务 ───────────────
class Job:
    """progress(job) 在下载线程里被调用；界面那边自己用 GLib.idle_add 转回主线程。"""

    def __init__(self, title, m3u8, extra, out_dir, work_root, threads=8, progress=None, limit=None):
        self.title, self.m3u8, self.extra = title, m3u8, extra
        self.out_dir, self.work_root, self.threads = out_dir, work_root, threads
        self.progress = progress or (lambda j: None)
        self.limit = limit                    # 自测用：只下前 N 个分片
        self.cancel = threading.Event()
        self.state = "等待中"                  # 等待中/下载中/合并中/完成/失败/已取消
        self.done = self.total = 0
        self.bytes = 0
        self.speed = 0.0
        self.duration = 0.0
        self.error = ""
        self.output = ""
        self.thread = None

    def start(self):
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def stop(self):
        self.cancel.set()

    def _set(self, state):
        self.state = state
        self.progress(self)

    def _run(self):
        work = None
        try:
            self._set("下载中")
            pl = load_playlist(self.m3u8, self.cancel)
            segs = pl.segments[: self.limit] if self.limit else pl.segments
            self.total, self.duration = len(segs), sum(pl.durations[: len(segs)])
            os.makedirs(self.work_root, exist_ok=True)
            work = os.path.join(self.work_root, f"job{int(time.time() * 1000)}")
            os.makedirs(work)
            # 加密分片的 key
            key_files = {}
            for _, _, kurl in pl.key_lines:
                if kurl and kurl not in key_files:
                    kp = os.path.join(work, f"key{len(key_files)}.bin")
                    with open(kp, "wb") as f:
                        f.write(http_get(add_params(kurl, self.extra), cancel=self.cancel))
                    key_files[kurl] = kp
            lock, t0, win = threading.Lock(), time.time(), []

            def one(i):
                path = os.path.join(work, f"{i:05d}.ts")
                data = http_get(add_params(segs[i], self.extra), cancel=self.cancel)
                with open(path, "wb") as f:
                    f.write(data)
                with lock:
                    self.done += 1
                    self.bytes += len(data)
                    now = time.time()
                    win.append((now, len(data)))
                    while win and now - win[0][0] > 5:
                        win.pop(0)
                    span = max(now - win[0][0], 1.0) if len(win) > 1 else max(now - t0, 1.0)
                    self.speed = sum(b for _, b in win) / span
                self.progress(self)

            with ThreadPoolExecutor(self.threads) as ex:
                futs = [ex.submit(one, i) for i in range(len(segs))]
                for fu in as_completed(futs):
                    if fu.exception():
                        self.cancel.set()
                        for f2 in futs:
                            f2.cancel()
                        raise fu.exception()
            if self.cancel.is_set():
                raise Cancelled()
            self._set("合并中")
            # 写一个指向本地文件的 m3u8，交给 ffmpeg（加密的话它会顺便解密）
            local = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:30", "#EXT-X-MEDIA-SEQUENCE:0"]
            keys = {idx: (line, url) for idx, line, url in pl.key_lines}
            for i in range(len(segs)):
                if i in keys:
                    line, url = keys[i]
                    if url:
                        line = re.sub(r'URI="[^"]+"', f'URI="{key_files[url]}"', line)
                    local.append(line)
                local.append(f"#EXTINF:{pl.durations[i]:.3f},")
                local.append(os.path.join(work, f"{i:05d}.ts"))
            local.append("#EXT-X-ENDLIST")
            lp = os.path.join(work, "local.m3u8")
            with open(lp, "w") as f:
                f.write("\n".join(local) + "\n")
            os.makedirs(self.out_dir, exist_ok=True)
            out = unique_path(self.out_dir, safe_name(self.title))
            tmp = out[:-4] + ".part.mp4"
            cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                   "-allowed_extensions", "ALL", "-protocol_whitelist", "file,crypto,data",
                   "-i", lp, "-c", "copy", "-bsf:a", "aac_adtstoasc", "-movflags", "+faststart", tmp]
            r = subprocess.run(cmd, capture_output=True, text=True)
            if r.returncode != 0:
                raise RuntimeError("ffmpeg 合并失败：" + r.stderr.strip()[-300:])
            os.replace(tmp, out)
            self.output = out
            self._set("完成")
        except Cancelled:
            self._set("已取消")
        except Exception as e:  # noqa: BLE001
            if self.cancel.is_set() and not self.error:
                self.state = "已取消"
            msg = str(e) or e.__class__.__name__
            if "reset" in msg.lower() or "104" in msg:
                msg = "服务器拒绝了连接。请在左边先点播放几秒，再点下载"
            self.error = msg
            self._set("失败")
        finally:
            if work:
                shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":   # 命令行：python3 hlsdl.py play.json 标题
    import sys
    pj = json.load(open(sys.argv[1]))
    u, _ = pick_stream(pj)
    print(u)
