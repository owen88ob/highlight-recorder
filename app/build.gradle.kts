plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.highlightrecorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.highlightrecorder"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "1.3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // ============================================================
        // 社区上传验签 secret(docs/03 §1:X-Signature 的 HMAC key)。
        // 从 local.properties 的 APP_SIGN_SECRET 注入;正式值由用户提供
        // (必须与社区站 deploy/.env 的 APP_SIGN_SECRET_V{versionCode} 一致,
        // 当前 versionCode=11 → 服务端配 APP_SIGN_SECRET_V11)。
        // ⚠️ 本期先走 BuildConfig(APK 可被反编译读出);
        // 生产硬化 = 挪进 NDK(libappsign.so),已列为后续项(§6.1 安全边界)。
        // ============================================================
        val localPropsFile = rootProject.file("local.properties")
        val appSignSecret = (
            if (localPropsFile.exists()) {
                localPropsFile.readLines()
                    .firstOrNull { it.trim().startsWith("APP_SIGN_SECRET=") }
                    ?.substringAfter('=')?.trim()
            } else {
                null
            }
            )?.takeIf { it.isNotEmpty() } ?: "dev-secret-change-me"
        if (appSignSecret == "dev-secret-change-me") {
            logger.warn("APP_SIGN_SECRET 未在 local.properties 配置:社区上传验签将失败(仅开发联调可用)")
        }
        buildConfigField("String", "APP_SIGN_SECRET", "\"$appSignSecret\"")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // ---- 社区功能(P7 App 侧;协议:D:\Project\Highlight_Recorder_Community\docs\03)----
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // 阿里云 OSS 直传(STS 分片断点续传);其内部 okhttp 由上面的 4.12.0 统一(实测兼容)
    implementation("com.aliyun.dpa:oss-android-sdk:2.9.21")
    // 上传任务(退后台继续,约束网络可用);选择理由见 upload/UploadWorker.kt 头注
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    // 注册页图形验证码 SVG 渲染(服务端下发 svg 文本)
    // 视频库内置观看页(Media3 ExoPlayer)
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")

    // 注册页图形验证码 SVG 渲染(服务端下发 svg 文本)
    implementation("com.caverock:androidsvg-aar:1.4")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
