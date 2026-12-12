package app.aiyixia

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        settings = Settings(getSharedPreferences("settings", MODE_PRIVATE))
        fetcher = Fetcher(this)
        downloads = Downloads(this)
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "下载进度", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "下载完成", NotificationManager.IMPORTANCE_DEFAULT))
        }
        downloads.load()
    }

    companion object {
        lateinit var app: App
        lateinit var settings: Settings
        lateinit var fetcher: Fetcher
        lateinit var downloads: Downloads
        const val CH_PROGRESS = "progress"
        const val CH_DONE = "done"
    }
}

/** 设置（SharedPreferences），用 Compose 状态包一层，界面改了马上生效。 */
class Settings(private val sp: SharedPreferences) {
    private fun b(k: String, d: Boolean) = mutableStateOf(sp.getBoolean(k, d))
    private fun i(k: String, d: Int) = mutableStateOf(sp.getInt(k, d))

    private val _skipStart = b("skipStart", true)
    private val _skipMid = b("skipMid", true)
    private val _concurrent = i("concurrent", 2)
    private val _threads = i("threads", 8)
    private val _rememberPos = b("rememberPos", true)
    private val _autoNext = b("autoNext", true)
    private val _wifiOnly = b("wifiOnly", false)
    private val _notify = b("notify", true)
    private val _speed = mutableStateOf(sp.getFloat("speed", 1f))
    private val _icon = mutableStateOf(sp.getString("icon", "app.aiyixia.IconDefault")!!)

    var skipStart: Boolean get() = _skipStart.value; set(v) { _skipStart.value = v; sp.edit().putBoolean("skipStart", v).apply() }
    var skipMid: Boolean get() = _skipMid.value; set(v) { _skipMid.value = v; sp.edit().putBoolean("skipMid", v).apply() }
    var concurrent: Int get() = _concurrent.value; set(v) { _concurrent.value = v; sp.edit().putInt("concurrent", v).apply() }
    var threads: Int get() = _threads.value; set(v) { _threads.value = v; sp.edit().putInt("threads", v).apply() }
    var rememberPos: Boolean get() = _rememberPos.value; set(v) { _rememberPos.value = v; sp.edit().putBoolean("rememberPos", v).apply() }
    var autoNext: Boolean get() = _autoNext.value; set(v) { _autoNext.value = v; sp.edit().putBoolean("autoNext", v).apply() }
    var wifiOnly: Boolean get() = _wifiOnly.value; set(v) { _wifiOnly.value = v; sp.edit().putBoolean("wifiOnly", v).apply() }
    var notify: Boolean get() = _notify.value; set(v) { _notify.value = v; sp.edit().putBoolean("notify", v).apply() }
    var speed: Float get() = _speed.value; set(v) { _speed.value = v; sp.edit().putFloat("speed", v).apply() }
    var icon: String get() = _icon.value; set(v) { _icon.value = v; sp.edit().putString("icon", v).apply() }

    fun getPos(key: String): Long = sp.getLong("pos_$key", 0)
    fun setPos(key: String, ms: Long) {
        sp.edit().apply { if (ms <= 0) remove("pos_$key") else putLong("pos_$key", ms) }.apply()
    }
}

/** 换桌面图标：启用选中的 activity-alias，停用其他的。 */
object IconSwitcher {
    fun apply(ctx: Context, alias: String) {
        val pm = ctx.packageManager
        val target = ComponentName(ctx.packageName, alias)
        pm.setComponentEnabledSetting(target, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        for ((name, _) in IconList.ALL) {
            if (name == alias) continue
            val c = ComponentName(ctx.packageName, name)
            val st = pm.getComponentEnabledSetting(c)
            // manifest 里只有默认图标是 enabled="true"，其余默认就是停用的
            val enabledNow = st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && name == "app.aiyixia.IconDefault")
            if (enabledNow) pm.setComponentEnabledSetting(c, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        }
        App.settings.icon = alias
    }
}
