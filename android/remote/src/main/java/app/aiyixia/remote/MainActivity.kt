package app.aiyixia.remote

import android.annotation.SuppressLint
import android.app.Application
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.aiyixia.Api
import app.aiyixia.Fetcher
import app.aiyixia.Playback
import app.aiyixia.Store
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory

class RemoteApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SingletonImageLoader.setSafe { c -> ImageLoader.Builder(c).components { add(OkHttpNetworkFetcherFactory(callFactory = { Api.http })) }.build() }
        projector = Projector(this)
        fetcher = Fetcher(this)
        store = Store(this)
        tablet = Playback(this, store, fetcher)
    }

    @SuppressLint("StaticFieldLeak")
    companion object {
        lateinit var projector: Projector
        lateinit var fetcher: Fetcher
        lateinit var store: Store
        /** 平板自己的播放器 */
        lateinit var tablet: Playback
    }
}

/** 爱壹夏点播台：平板上找片，点一下，投影仪就开始放；也可以断开投影仪，就在平板上放。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        setContent { RemoteApp(RemoteApplication.projector) }
    }

    override fun onResume() { super.onResume(); hideBars(); RemoteApplication.projector.resume() }
    override fun onPause() { super.onPause(); RemoteApplication.projector.pause() }
    override fun onStop() { super.onStop(); RemoteApplication.tablet.setPlay(false) }      // 切走就暂停，记住位置
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }

    private fun hideBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
