package app.aiyixia

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException

/**
 * ExoPlayer 的数据源，处理 ayx://job/<任务>/... 地址：
 * - index.m3u8：按 index.json 现拼的本地 HLS 点播列表（完整时长，可以随便拖）
 * - seg/<n>.ts：第 n 个分片；还没下好就等它下好（并让下载任务优先下它）——这就是边下边播
 * - key/<文件>：加密分片的密钥
 */
@UnstableApi
class AyxDataSource : BaseDataSource(false) {
    private var data: ByteArray? = null
    private var pos = 0
    private var left = 0
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val segs = dataSpec.uri.pathSegments                 // [<id>, index.m3u8] / [<id>, seg, n.ts] / [<id>, key, f]
        val job = App.downloads.jobs.firstOrNull { it.id == segs.getOrNull(0) } ?: throw IOException("视频已被删除")
        val bytes = when (segs.getOrNull(1)) {
            "index.m3u8" -> playlist(job).toByteArray()
            "seg" -> {
                val p = segs[2].substringBefore(".").toInt()
                val f = job.request(p) ?: throw IOException("分片 $p 还没下好（下载已暂停或失败）")
                f.readBytes()
            }
            "key" -> File(job.dir, File(segs[2]).name).readBytes()
            else -> throw IOException("未知地址 ${dataSpec.uri}")
        }
        data = bytes
        pos = dataSpec.position.toInt().coerceAtMost(bytes.size)
        left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) bytes.size - pos else minOf(dataSpec.length.toInt(), bytes.size - pos)
        transferStarted(dataSpec)
        return left.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (left == 0) return C.RESULT_END_OF_INPUT
        val n = minOf(length, left)
        System.arraycopy(data!!, pos, buffer, offset, n)
        pos += n
        left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (data != null) {
            data = null
            transferEnded()
        }
        uri = null
    }

    companion object {
        val factory = DataSource.Factory { AyxDataSource() }

        fun indexUri(job: Job): Uri = Uri.parse("ayx://job/${job.id}/index.m3u8")

        fun playlist(job: Job): String {
            val idx = job.index ?: throw IOException("播放列表还没准备好")
            val segs = idx.getJSONArray("segs")
            var top = 10.0
            for (k in 0 until segs.length()) top = maxOf(top, segs.getJSONObject(k).getDouble("d"))
            val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            sb.append("#EXT-X-TARGETDURATION:${top.toInt() + 1}\n#EXT-X-MEDIA-SEQUENCE:0\n")
            for (k in 0 until segs.length()) {
                val s = segs.getJSONObject(k)
                if (s.optBoolean("disc")) sb.append("#EXT-X-DISCONTINUITY\n")
                if (s.has("key")) {
                    val kf = s.optString("keyFile")
                    sb.append(if (kf.isEmpty()) s.getString("key") else
                        s.getString("key").replace(Regex("URI=\"[^\"]+\""), "URI=\"ayx://job/${job.id}/key/$kf\"")).append('\n')
                }
                sb.append("#EXTINF:%.3f,\n".format(java.util.Locale.US, s.getDouble("d")))
                sb.append("ayx://job/${job.id}/seg/$k.ts\n")
            }
            sb.append("#EXT-X-ENDLIST\n")
            return sb.toString()
        }
    }
}
