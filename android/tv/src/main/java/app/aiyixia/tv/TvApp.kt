package app.aiyixia.tv

import android.app.Application
import app.aiyixia.Api
import app.aiyixia.Fetcher
import app.aiyixia.Playback
import app.aiyixia.Store
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory

class TvApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SingletonImageLoader.setSafe { c ->
            ImageLoader.Builder(c)
                .components { add(OkHttpNetworkFetcherFactory(callFactory = { Api.http })) }
                .memoryCache { MemoryCache.Builder().maxSizeBytes(40L * 1024 * 1024).build() }
                .build()
        }
        store = Store(this)
        fetcher = Fetcher(this)
        core = Playback(this, store, fetcher, BuildConfig.VERSION_CODE)
        ControlServer(core).start()
    }

    companion object {
        lateinit var store: Store
        lateinit var fetcher: Fetcher
        lateinit var core: Playback
    }
}
