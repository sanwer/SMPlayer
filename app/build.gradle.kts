import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 发布签名可选：优先读仓库根目录的 keystore.properties（不入库），
// 其次读同名 Gradle 属性或环境变量。四项齐全且证书文件存在时才启用签名，
// 否则 release 产出未签名 APK，debug 回退到默认调试签名。
val signingProperties = Properties()
val signingPropertiesFile = rootProject.file("keystore.properties")
if (signingPropertiesFile.exists()) {
    signingPropertiesFile.inputStream().use { signingProperties.load(it) }
}

fun signingValue(key: String): String? =
    (signingProperties.getProperty(key)
        ?: providers.gradleProperty(key).orNull
        ?: System.getenv(key))?.takeIf { it.isNotBlank() }

val signingStoreFile = signingValue("RELEASE_STORE_FILE")?.let { rootProject.file(it) }
val signingEnabled = signingStoreFile != null && signingStoreFile.exists() &&
    signingValue("RELEASE_STORE_PASSWORD") != null &&
    signingValue("RELEASE_KEY_ALIAS") != null &&
    signingValue("RELEASE_KEY_PASSWORD") != null

android {
    namespace = "com.sanwer.smplayer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sanwer.smplayer"
        minSdk = 21
        targetSdk = 34

        // 版本号规则：主版本号.次版本号.修订号
        // 大功能变动自增主版本号，多项功能增减自增次版本号，小更新或修复自增修订号
        versionCode = 107
        versionName = "1.18.49"

        ndk {
            // libVLC 只保留主流 ARM 架构，控制安装包体积
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 签名信息来自本机 keystore.properties / 环境变量，仓库内不保存证书与口令
    signingConfigs {
        if (signingEnabled) {
            create("release") {
                storeFile = signingStoreFile
                storePassword = signingValue("RELEASE_STORE_PASSWORD")
                keyAlias = signingValue("RELEASE_KEY_ALIAS")
                keyPassword = signingValue("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // 配好证书时 debug 与 release 共用同一套签名，保证真机覆盖安装行为一致
            if (signingEnabled) signingConfig = signingConfigs.getByName("release")
        }
        release {
            if (signingEnabled) signingConfig = signingConfigs.getByName("release")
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
        viewBinding = true
    }

    // 输出 APK 命名：SMPlayer-<编译版本>.apk（如 SMPlayer-debug.apk）
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl)
                .outputFileName = "SMPlayer-$name.apk"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.media:media:1.7.0")
    // libVLC 解码 FLAC/ALAC/APE/WavPack/WAV/AIFF/TTA/DSD 等常见无损格式
    implementation("org.videolan.android:libvlc-all:3.6.4")

    testImplementation("junit:junit:4.13.2")
}

// 依赖库自动带入的 profileinstaller 对我们无用，全局切掉
// 注意：androidx.startup 不能排除 —— emoji2 的 Manifest 声明了 InitializationProvider，
// 只删依赖不删声明会导致启动即 ClassNotFoundException 崩溃。
configurations.configureEach {
    exclude(group = "androidx.profileinstaller", module = "profileinstaller")
}
