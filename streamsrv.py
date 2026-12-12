"""爱壹夏 · 边下边播：本机 127.0.0.1 上的小服务器，把下载中的任务包装成完整的 HLS 点播列表。
播放器要的分片还没下好时，这里会等它下好（并让下载任务优先下它），所以拖动进度条也能用。"""
import http.server
import os
import threading
import time
import urllib.parse

DEBUG = bool(os.environ.get("AYX_DEBUG"))


class StreamServer:
    def __init__(self):
        self.jobs = {}                 # id → Job
        srv = self

        class H(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def _send(self, code, body=b"", ctype="text/plain"):
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-cache")
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(body)

            def do_HEAD(self):
                self.do_GET()

            def do_GET(self):
                parts = urllib.parse.urlsplit(self.path).path.strip("/").split("/")
                try:
                    if parts[0] == "p" and len(parts) == 2:              # /p/<id>.m3u8
                        job = srv.jobs.get(parts[1].rsplit(".", 1)[0])
                        if not job or not job.pl:
                            return self._send(404)
                        jid = parts[1].rsplit(".", 1)[0]

                        def uri(p, idx):
                            if p < 0:
                                return f"/k/{jid}/{os.path.basename(idx)}"
                            return f"/s/{jid}/{p}.ts"
                        body = job.local_m3u8(uri_for=uri).encode()
                        return self._send(200, body, "application/vnd.apple.mpegurl")
                    if parts[0] == "s" and len(parts) == 3:              # /s/<id>/<pos>.ts
                        job = srv.jobs.get(parts[1])
                        if not job:
                            return self._send(404)
                        t0 = time.time()
                        path = job.request(int(parts[2].split(".")[0]))
                        if DEBUG:
                            print(f"[srv] seg {parts[2]} wait {time.time() - t0:.1f}s ok={bool(path)}", flush=True)
                        if not path or not os.path.exists(path):
                            return self._send(503)
                        with open(path, "rb") as f:
                            data = f.read()
                        return self._send(200, data, "video/mp2t")
                    if parts[0] == "k" and len(parts) == 3:              # /k/<id>/<key 文件>
                        job = srv.jobs.get(parts[1])
                        p = os.path.join(job.work, os.path.basename(parts[2])) if job else ""
                        if not p or not os.path.exists(p):
                            return self._send(404)
                        with open(p, "rb") as f:
                            return self._send(200, f.read(), "application/octet-stream")
                except (BrokenPipeError, ConnectionResetError):
                    return
                except Exception:  # noqa: BLE001
                    return self._send(500)
                self._send(404)

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_port
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def url_for(self, jid, job):
        self.jobs[jid] = job
        return f"http://127.0.0.1:{self.port}/p/{jid}.m3u8"

    def stop(self):
        self.httpd.shutdown()
