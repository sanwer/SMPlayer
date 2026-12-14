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

Windows 下用 `gradlew.bat`。签名：`app/build.gradle.kts` 读取
`gradle.properties` 里的 `RELEASE_STORE_FILE` / `RELEASE_STORE_PASSWORD` /
`RELEASE_KEY_ALIAS` / `RELEASE_KEY_PASSWORD`，请填入自己的 keystore；
四项缺省时按未签名（debug 用默认调试签名）构建，不要把私钥提交到仓库。

## 依赖与许可

- libVLC 3.6.4（VideoLAN 项目）：音频解码，GNU LGPL v2.1 或更高版本；
  本项目未修改其源码，库以动态库形式随 APK 分发，源码与许可见
  <https://www.videolan.org>。
- AndroidX 与 Material Components：界面组件，Apache License 2.0，
  见 <https://developer.android.com/jetpack>。
- Kotlin 标准库与 Gradle 构建工具：各自沿用 Apache License 2.0。

本项目自身的源码以 MIT License 发布，见 [LICENSE](LICENSE)。

## 说明

- 应用不申请网络权限，播放记录、歌词偏移与偏好只保存在本机；
- 批量重命名需要「所有文件访问」权限，仅在你确认执行时才会修改文件；
- 仓库内的开发与提交约定见 [CONTRIBUTING.md](CONTRIBUTING.md)。
