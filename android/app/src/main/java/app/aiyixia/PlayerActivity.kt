package app.aiyixia

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import java.io.File

/** 自带播放器：播已下载的视频，或者边下边播。可连续播放同一部剧的多集。 */
@UnstableApi
class PlayerActivity : Activity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var title: TextView
    private lateinit var speedBtn: TextView
    private lateinit var topBar: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val windowJob = ArrayList<String?>()      // 播放列表第 n 项属于哪个任务（广告项为 null）
    private var lastIndex = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val ids = intent.getStringArrayExtra("ids") ?: run { finish(); return }
        val start = intent.getIntExtra("index", 0)

        player = ExoPlayer.Builder(this).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build()
        player.pauseAtEndOfMediaItems = !App.settings.autoNext
        view = PlayerView(this).apply {
            this.player = this@PlayerActivity.player
            setShowNextButton(true); setShowPreviousButton(true)
            setShowFastForwardButton(true); setShowRewindButton(true)
            keepScreenOn = true
            setBackgroundColor(Color.BLACK)
        }
        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(dp(20), dp(14), dp(20), dp(14))
            gravity = Gravity.START
        }
        // 右上角的倍速按钮：1× / 1.5× / 2× / 3× / 4×，选过的倍速会记住
        speedBtn = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0x66000000) }
            setOnClickListener { chooseSpeed() }
        }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(16), 0)
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(speedBtn, LinearLayout.LayoutParams(-2, -2))
        }
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> topBar.visibility = v })
        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        root.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(root)

        // 播放列表：每集前面可能有片头广告（关闭「跳过开头广告」时下载的）
        val sources = ArrayList<MediaSource>()
        var startWindow = 0
        val hls = HlsMediaSource.Factory(AyxDataSource.factory).setAllowChunklessPreparation(true)
        val prog = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(this))
        ids.forEachIndexed { k, id ->
            val job = App.downloads.jobs.firstOrNull { it.id == id } ?: return@forEachIndexed
            val idx = job.index ?: return@forEachIndexed
            val pre = idx.optJSONArray("preroll")
            if (k == start) startWindow = sources.size
            if (pre != null) for (a in 0 until pre.length()) {
                val f = File(job.dir, pre.getString(a))
                if (!f.exists()) continue
                sources += prog.createMediaSource(
                    MediaItem.Builder().setUri(Uri.fromFile(f))
                        .setMediaMetadata(MediaMetadata.Builder().setTitle("广告 · ${job.name}").build()).build(),
                )
                windowJob += null
            }
            sources += hls.createMediaSource(
                MediaItem.Builder().setUri(AyxDataSource.indexUri(job)).setMimeType(MimeTypes.APPLICATION_M3U8)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(job.name).build()).build(),
            )
            windowJob += job.id
        }
        if (sources.isEmpty()) { Toast.makeText(this, "视频还没准备好", Toast.LENGTH_SHORT).show(); finish(); return }
        // 从这一集的正片开始（跳过它前面的广告项时以正片为准记进度）
        val mainWindow = (startWindow until windowJob.size).firstOrNull { windowJob[it] != null } ?: startWindow
        val firstWindow = if (windowJob.getOrNull(startWindow) == null) startWindow else mainWindow
        player.setMediaSources(sources)
        val resume = windowJob[firstWindow]?.let { if (App.settings.rememberPos) App.settings.getPos(it) else 0 } ?: 0
        player.seekTo(firstWindow, resume)
        if (resume > 5000) Toast.makeText(this, "从 ${Hls.fmt(resume / 1000.0)} 继续播放", Toast.LENGTH_SHORT).show()
        setSpeed(App.settings.speed.takeIf { it in SPEEDS } ?: 1f, announce = false)
        player.prepare()
        player.playWhenReady = true
        lastIndex = firstWindow

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
                // 上一项放完了：进度清零；切到新的一集：读它的进度
                if (lastIndex >= 0 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) windowJob.getOrNull(lastIndex)?.let { App.settings.setPos(it, 0) }
                else savePos(lastIndex)
                lastIndex = player.currentMediaItemIndex
                title.text = mediaItem?.mediaMetadata?.title ?: ""
                val id = windowJob.getOrNull(lastIndex)
                if (id != null && App.settings.rememberPos && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    val p = App.settings.getPos(id)
                    if (p > 5000) player.seekTo(p)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(this@PlayerActivity, "播放出错：${error.cause?.message ?: error.errorCodeName}", Toast.LENGTH_LONG).show()
            }
        })
        title.text = player.currentMediaItem?.mediaMetadata?.title ?: ""
        main.postDelayed(saver, 5000)
    }

    private val saver = object : Runnable {
        override fun run() {
            savePos(player.currentMediaItemIndex)
            main.postDelayed(this, 5000)
        }
    }

    private fun savePos(window: Int) {
        val id = windowJob.getOrNull(window) ?: return
        if (window != player.currentMediaItemIndex) return
        val pos = player.currentPosition
        val dur = player.duration
        App.settings.setPos(id, if (dur > 0 && pos > dur - 20_000) 0 else pos)
    }

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) {
            savePos(player.currentMediaItemIndex)
            player.pause()
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(saver)
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

    private fun label(r: Float) = (if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()) + "×"

    private fun setSpeed(r: Float, announce: Boolean = true) {
        player.setPlaybackSpeed(r)          // ExoPlayer 变速不变调
        App.settings.speed = r
        speedBtn.text = if (r == 1f) "倍速" else label(r)
        if (announce) Toast.makeText(this, if (r == 1f) "正常速度" else "${label(r)} 倍速播放", Toast.LENGTH_SHORT).show()
    }

    private fun chooseSpeed() {
        val cur = SPEEDS.indexOf(player.playbackParameters.speed).coerceAtLeast(0)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("倍速播放")
            .setSingleChoiceItems(SPEEDS.map { label(it) }.toTypedArray(), cur) { d, i -> setSpeed(SPEEDS[i]); d.dismiss() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        val SPEEDS = listOf(1f, 1.5f, 2f, 3f, 4f)

        fun open(ctx: Context, ids: List<String>, index: Int) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("ids", ids.toTypedArray()).putExtra("index", index))
        }
    }

    @Suppress("unused") private fun hideTitle() { title.visibility = View.GONE }
}
