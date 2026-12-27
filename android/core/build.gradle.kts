plugins { id("com.android.library") }

// 手机版、投影仪版、平板点播台共用：找片、取播放地址、解析播放列表
android {
    namespace = "app.aiyixia.core"
    compileSdk = 37
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(platform("androidx.compose:compose-bom:2026.09.00"))
    api("androidx.compose.runtime:runtime")
    api("androidx.media3:media3-exoplayer:1.11.1")
    api("androidx.media3:media3-exoplayer-hls:1.11.1")
    api("androidx.media3:media3-datasource-okhttp:1.11.1")
    api("androidx.media3:media3-ui:1.11.1")
    api("com.squareup.okhttp3:okhttp:5.5.1")
    api("androidx.webkit:webkit:1.14.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
