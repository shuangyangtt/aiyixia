package app.aiyixia.tv

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import app.aiyixia.Playback

/**
 * 平板的控制通道。平板用 WiFi ADB 连上投影仪后，经 `localabstract:aiyixia-tv` 发一行 JSON，收一行 JSON。
 * 不开网络端口；只接受 ADB（shell / root）发来的连接，局域网里的其他设备和投影仪上的其他应用都用不了。
 */
class ControlServer(private val core: Playback) {
    fun start() {
        Thread({
            val server = try { LocalServerSocket(NAME) } catch (e: Exception) { Log.w(TAG, "no control socket", e); return@Thread }
            while (true) {
                val s = try { server.accept() } catch (e: Exception) { Log.w(TAG, "accept", e); Thread.sleep(500); continue }
                Thread({ s.use { handle(it) } }, "control").start()
            }
        }, "control-accept").apply { isDaemon = true; start() }
    }

    private fun handle(s: LocalSocket) {
        try {
            val uid = s.peerCredentials.uid
            if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) return
            s.soTimeout = 5000
            val line = s.inputStream.bufferedReader().readLine() ?: return
            val answer = try {
                runBlocking { withContext(Dispatchers.Main) { core.command(JSONObject(line)) } }
            } catch (e: Exception) { JSONObject().put("fail", e.toString()) }
            s.outputStream.write((answer.toString() + "\n").toByteArray())
            s.outputStream.flush()
        } catch (e: Exception) { Log.w(TAG, "control", e) }
    }

    companion object {
        const val NAME = "aiyixia-tv"
        const val TAG = "AyxControl"
    }
}
