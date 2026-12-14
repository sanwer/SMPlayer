plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sanwer.smplayer"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sanwer.smplayer"
        minSdk = 21
        targetSdk = 34

        // 版本号规则：主版本号.次版本号.修订号
        // 大功能变动自增主版本号，多项功能增减自增次版本号，小更新或修复自增修订号
        versionCode = 102
        versionName = "1.18.44"

        ndk {
            // libVLC 只保留主流 ARM 架构，控制安装包体积
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 签名信息取自仓库内 gradle.properties（私有仓库随代码提交），
    // debug 与 release 共用同一套证书，保证任意环境、任意账号构建出的包签名一致
    signingConfigs {
        create("release") {
            storeFile = rootProject.file(providers.gradleProperty("RELEASE_STORE_FILE").get())
            storePassword = providers.gradleProperty("RELEASE_STORE_PASSWORD").get()
            keyAlias = providers.gradleProperty("RELEASE_KEY_ALIAS").get()
            keyPassword = providers.gradleProperty("RELEASE_KEY_PASSWORD").get()
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            signingConfig = signingConfigs.getByName("release")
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
