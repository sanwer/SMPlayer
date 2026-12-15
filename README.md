# SMPlayer（Android）

一个完全离线的本地音乐播放器，面向喜欢把音乐存在手机里的用户：打开即扫描本机音频，
直接播放，不联网、不上传任何数据。

## 功能

- 扫描范围可选整个存储或指定目录，并按最小时长过滤铃声、提示音；
- 基于 libVLC 解码，覆盖常见无损与有损格式：
  无损 FLAC / ALAC / APE / WavPack / WAV / AIFF / TTA / DSD，
  有损 MP3 / AAC（M4A/M4B）/ OGG / Opus / MPC / WMA / MP2 / AC3；
- 歌词：同名 `.lrc` 与音频内嵌歌词，两者可分别开关；双语歌词只显示原文，
  支持逐字染色、按曲微调偏移（偏移优先写回 `.lrc`，不可写时只记在本机）；
- 列表：按标题/歌手/专辑/时长排序，双行标题与歌手，滚动与拖动滚动条结束后吸附整行；
- 批量统一命名：常用格式下拉 + 可直接编辑，支持歌名/歌手/专辑/序号占位符，
  重命名前预览结果并提示同名冲突、字段缺失；
- 播放卡片、通知栏与锁屏媒体卡片、睡眠定时、随机与循环模式。

## 构建

环境要求：JDK 17、Android SDK（compileSdk 34 / targetSdk 34，minSdk 21）。

```bash
./gradlew assembleDebug        # 产出 app/build/outputs/apk/debug/SMPlayer-debug.apk
./gradlew testDebugUnitTest    # 单元测试
```

Windows 下用 `gradlew.bat`。发布签名是可选的：在仓库根目录新建
`keystore.properties`（已被 `.gitignore` 忽略），或在构建环境里设置同名环境变量
`RELEASE_STORE_FILE` / `RELEASE_STORE_PASSWORD` / `RELEASE_KEY_ALIAS` /
`RELEASE_KEY_PASSWORD`，`app/build.gradle.kts` 会自动启用签名；四项缺省时 release
产出未签名 APK，debug 回退到默认调试签名。证书与口令不要提交到仓库。

## 依赖与许可

源码仓库：<https://github.com/sanwer/SMPlayer>。第三方组件的完整清单、NOTICE 与
Apache-2.0 全文见 [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt)；同一份文本
随 APK 分发（`res/raw/third_party_notices.txt`），可在应用「关于 → 开源许可」页
离线阅读。

### libVLC（LGPL-2.1 或更高版本）

- 版本：`org.videolan.android:libvlc-all:3.6.4`，上游 VLC 3.0.22-rc1，构建标识
  `3.0.22-rc1-20-g9306ddb224`（取自 APK 内 `libvlc.so` 的版本字符串）。
- 许可：GNU LGPL v2.1 或更高版本。本项目未修改其源码，libVLC 以独立动态库形式随
  APK 分发，应用通过动态链接调用。
- 源码标签：<https://code.videolan.org/videolan/vlc/-/tree/3.0.22-rc1>；二进制取自
  Maven Central（`libvlc-all-3.6.4.aar`，SHA-1
  `16c52e88095bf06db09b1f8b9455a5c5801155c7`）。
- 书面要约：随包分发的是 libVLC 的一次完整构建——`libvlc.so` 约 41 MB，解码器、
  解复用器等模块已静态并入这一个动态库，另含 `libvlcjni.so`、`libc++_shared.so`
  与 `assets` 下的 lua 脚本、HRTF 数据。按 LGPL 2.1 §6 提供对应的全部源码
  （含构建脚本与工具链说明）：自本版本发布之日起 **三年内有效**，在
  <https://github.com/sanwer/SMPlayer> 提交 issue 索取即可，仅收取介质与传输成本。
  要约覆盖整个 libVLC 构建，不限于上游仓库链接。
- 可替换 / 可重链接（LGPL 2.1 §6）：你可以修改 libVLC 并以修改后的库与本应用一起
  使用——解压 APK、替换 `lib/<abi>/` 下的 `.so` 后重新签名，或用本仓库源码配合
  替换后的库重新构建。重新签名后的包不能覆盖安装官方签名版本，需先卸载（会清除
  本机数据）。
- libVLC 使用的 `libc++_shared.so` 为 Apache-2.0 WITH LLVM-exception（部分文件
  MIT），条款见 [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt) 第五节。

### AndroidX 与 Material

- AndroidX 与 Material Components：Apache License 2.0，见
  <https://developer.android.com/jetpack>。这些构件内不含单独的 NOTICE 文件，
  许可全文与署名见 [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt) 第三、四节。
- Kotlin 标准库与协程、Gradle 构建工具：各自沿用 Apache License 2.0。

本项目自身的源码以 MIT License 发布，见 [LICENSE](LICENSE)。

## 说明

- 应用不申请网络权限，播放记录、歌词偏移与偏好只保存在本机；
- 存储权限：只申请音频读取（Android 13+ 为 `READ_MEDIA_AUDIO`，更低版本为
  `READ_EXTERNAL_STORAGE`），**不申请全盘存储权限**。扫描、播放与删除走 MediaStore；
- Android 11 及以上按文件路径读写共享目录已不可用，因此读取同名 `.lrc`、批量重命名、
  写入媒体标签需要你在应用内用系统选择器授权一个「媒体目录」（只授予该目录的读写）；
  写入标签时若该文件不在已授权目录内，会再向系统申请这一次的写授权；
- Android 10 及以下由系统允许直接按路径访问，写操作申请存储写权限即可；
- 仓库内的开发与提交约定见 [CONTRIBUTING.md](CONTRIBUTING.md)。
- 隐私政策托管页见 [docs/privacy-policy.html](docs/privacy-policy.html)：单文件、内联样式、无脚本与外部资源，由仓库 `docs/` 目录发布到 `https://sanwer.com/SMPlayer/privacy-policy.html`；正文与应用内文本一致，联系邮箱与备案号留空待填。
