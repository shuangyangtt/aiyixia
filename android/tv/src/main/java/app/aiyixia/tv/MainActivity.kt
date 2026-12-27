package app.aiyixia.tv

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

class MainActivity : ComponentActivity() {
    private val core get() = TvApp.core
    private val keys by lazy { PlayerKeys(core) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val verify by TvApp.fetcher.needVerify.collectAsState()
            LaunchedEffect(core.item != null) {
                val f = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                if (core.item != null) window.addFlags(f) else window.clearFlags(f)
            }
            Box(Modifier.fillMaxSize().background(C.bg)) {
                // 取播放地址用的网页垫在最底下，平时被界面完全盖住
                AndroidView(factory = { ctx ->
                    FrameLayout(ctx).apply {
                        fun attach() {
                            removeAllViews()
                            val w = TvApp.fetcher.web
                            (w.parent as? ViewGroup)?.removeView(w)
                            addView(w)
                        }
                        attach()
                        TvApp.fetcher.onWebRecreated = { attach() }
                    }
                }, update = { f ->
                    // 平时不能让遥控器选到看不见的网页；要人机验证时才交给它
                    f.descendantFocusability = if (verify) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    if (verify) TvApp.fetcher.web.requestFocus(View.FOCUS_DOWN)
                }, modifier = Modifier.fillMaxSize())
                if (verify) Column(Modifier.fillMaxWidth().background(C.bg).padding(30.dp, 12.dp)) {
                    T("网站要求确认你不是机器人，请用遥控器完成下面的验证", size = 20.sp, bold = true)
                } else Box(Modifier.fillMaxSize().background(C.bg)) {
                    if (core.item != null) PlayerPage(core, keys)
                    else when (val s = Nav.screen) {
                        Screen.Home -> HomePage(core)
                        Screen.Search -> SearchPage(core)
                        Screen.Settings -> SettingsPage(core)
                        Screen.Browse -> BrowsePage(core)
                        is Screen.Detail -> DetailPage(core, s.item, s.from)
                    }
                }
            }
        }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (core.item != null && !TvApp.fetcher.needVerify.value && keys.onKey(e)) return true
        return super.dispatchKeyEvent(e)
    }

    override fun onStart() { super.onStart(); core.foreground = true }

    override fun onStop() {
        super.onStop()
        core.foreground = false
        core.setPlay(false)          // 回到投影仪主页就暂停，记住位置
    }
}
