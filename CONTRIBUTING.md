# SMPlayer 开发与提交约定

本文件是仓库唯一的开发约定入口，换设备、换账号或新会话接手时先读这里。

## 1. 工程概览

- 单模块 Android 工程（`app/`），Kotlin + ViewBinding + Material 3，播放内核为 libVLC，最低 API 21。
- 源码：`app/src/main/java/com/sanwer/smplayer/`；布局与资源：`app/src/main/res/`；单元测试：`app/src/test/`。
- 仓库不维护交接清单类文档，约定与结论以本文件和提交说明为准；本文件有变更时随对应改动一起提交。

## 2. 构建环境

- 一律使用系统环境变量，**不要创建 `local.properties`**：
  - `ANDROID_HOME` / `ANDROID_SDK_ROOT`：Android SDK 根目录
  - `JAVA_HOME`：JDK 17
- 工程使用 Gradle 8.7 + AGP 8.x，一律用仓库内的 wrapper（`gradlew` / `gradlew.bat`，
  版本与校验和由 `gradle/wrapper/gradle-wrapper.properties` 固定），不依赖本机安装的 Gradle。
  构建示例（尖括号处按本机实际替换，不要把本机绝对路径写进仓库）：

```powershell
$env:ANDROID_HOME = '<Android SDK 根目录>'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:JAVA_HOME = '<JDK 17 根目录>'
./gradlew.bat :app:assembleDebug --console=plain
```

- 默认 shell 不继承环境变量时，在命令进程内注入；依赖拉取慢可加本地镜像 init 脚本（`-I <init.gradle>`），脚本本身不入库。
- 单元测试：`gradle.bat :app:testDebugUnitTest`（标签写入等纯逻辑改动的必跑项）。

### 2.1 签名配置

- 公开仓库内不保存任何证书与口令。需要签名包时，在本机仓库根目录新建 `keystore.properties`（已被 `.gitignore` 忽略，**不要提交**）：

```properties
RELEASE_STORE_FILE=C:/Users/<用户名>/keys/smplayer-release.jks
RELEASE_STORE_PASSWORD=<store 口令>
RELEASE_KEY_ALIAS=smplayer
RELEASE_KEY_PASSWORD=<key 口令>
```

- 也可以同名环境变量注入，读取顺序为 `keystore.properties` > Gradle 属性 > 环境变量。
- 四项齐全且 `RELEASE_STORE_FILE` 指向的证书存在时，`app/build.gradle.kts` 自动创建 `signingConfigs.release`；缺任一项则不启用签名，release 产出未签名 APK、debug 回退到默认调试签名。
- 配好签名时 **debug 与 release 共用这套证书**：`buildTypes.debug` 与 `buildTypes.release` 都指向 `signingConfigs.release`，保证跨设备构建出的包签名一致，`adb install -r` 行为统一。
- `keystore/`、`*.jks`、`*.keystore`、`keystore.properties` 均在 `.gitignore` 内；私钥与口令只放在本机或发布机的安全位置，发布证书一旦更换，已装设备只能卸载重装（数据会清空）。
- 正式包签名校验：`apksigner verify --print-certs app/build/outputs/apk/release/SMPlayer-release.apk`。

## 3. 构建产物

- 输出目录：`app/build/outputs/apk/debug|release/`，产物名由 `app/build.gradle.kts` 的 `applicationVariants` 统一生成为 `SMPlayer-<variant>.apk`（如 `SMPlayer-debug.apk`）；不要另建输出目录或手工改名。
- `build/`、`.gradle/`、`.screenshots/`、`*.apk` 均不入库；APK 由构建生成，不提交。

## 4. 版本号与提交规则

- `versionName` 采用主版本号.次版本号.修订号：大功能变动自增主版本号，多项功能增减自增次版本号，小更新或修复自增修订号。
- **每次提交前同步更新版本号**：`versionName` 与 `versionCode` 一起改（`app/build.gradle.kts`）；一次提交包含多项改动时只递增一次。
- `versionCode` 必须严格递增，且高于当前设备已安装版本，否则 `adb install -r` 会被拒绝。
- 允许按需合并提交：相关小项可放进同一次提交，不必逐项拆分；但一次提交只包含本次相关内容，提交前用 `git status` 确认无无关文件混入。
- 提交说明首行为 `vX.Y.Z 中文简述`（与本次版本号一致），正文可补成因、改法与验证结论；纯文档提交可用 `docs:` 前缀。
- 不提交构建产物、日志、截图等本地文件；破坏性 Git 操作（force push、reset 等）只在明确要求时执行。
- **推送（push）必须先获得用户对本次推送的明确同意，不得自动推送**；一次授权只对一次推送有效，即使说过「自动推送」，也不延续到后续推送。提交（commit）按上述惯例正常执行。

## 5. 编码与文件规范

### 5.1 文件编码

- Kotlin / Java 源码、XML 布局与资源、Gradle（`.kts`）、Markdown 统一使用 **UTF-8、不带 BOM**；提交内容不得出现乱码。
- 编辑既有文件时保持其原有编码与换行风格（CRLF/LF），不做整文件重新编码或换行符转换；执行格式化时只提交本次真实改动。
- 新建文件按 UTF-8 无 BOM 保存，换行风格与同目录既有文件一致。

### 5.2 文案

- 用户可见文本（界面文案、`contentDescription`、Toast、菜单、通知、对话框）统一放 `app/src/main/res/values/strings.xml`，代码与布局中不硬编码中文字符串。
- 带变量的文案用占位符（`%1$s` / `%1$d`）并在 `strings.xml` 里声明，避免代码内拼接中文句子。
- 同一含义只保留一条字符串资源，新增前先查重。

### 5.3 命名与结构

- 包名固定 `com.sanwer.smplayer`，源码平铺在该包下，一个文件一个主要职责，不为单次逻辑新建工具类。
- 类名 UpperCamel（`SongAdapter`），函数与变量 lowerCamel，常量 UPPER_SNAKE（`PAYLOAD_STATE`），与既有代码保持一致。
- 资源命名沿用现有前缀：布局 `activity_*` / `dialog_*` / `item_*` / `view_*`，图标 `ic_*`，背景 `bg_*`，颜色与字符串 snake_case；主题与样式沿用 `Theme.SMPlayer`、`SMPlayer*` 命名。
- XML 布局沿用现有风格：根布局优先 `LinearLayout` / `FrameLayout`，尺寸单位 dp/sp，间距用 `padding` / `margin`，不引入与现有风格冲突的写法。
- 底部播放卡的主控制键（上一首 / 播放暂停 / 下一首）触控区不小于 48dp，中间播放键可略大以形成层级；键间距统一取 `@dimen/player_control_gap`，在 `values/`、`values-sw360dp/`、`values-sw400dp/`、`values-sw600dp/` 按屏宽分档，不在布局里写死像素。

### 5.4 代码风格

- 4 空格缩进；注释用中文，只解释不直观的逻辑（成因、边界、性能取舍），不给显而易见的代码加注释。
- 不做与本次需求无关的重构、改名或全文件格式化，保持 diff 聚焦。

### 5.5 依赖与许可

- 新增或升级第三方依赖时同步更新 `THIRD-PARTY-NOTICES.txt`（仓库根目录）与 `app/src/main/res/raw/third_party_notices.txt`，两份内容必须完全一致；后者随 APK 分发，展示在应用「关于 → 开源许可」页。
- libVLC 版本变化时同步更新源码标签、构建标识（APK 内 `libvlc.so` 的版本字符串）与 Maven 二进制 SHA-1，README 的开源要约与新版本保持一致。

## 6. 歌词约定

- 双语 `.lrc`（`原文 / 译文`）只显示原文：解析阶段统一调用 `Lyrics.primaryText()` 去掉斜杠后的译文，播放卡歌词区与通知/锁屏媒体卡片都只出现原文。
- `.lrc` 的 `[offset:]` 正值表示歌词提前，与 App「歌词偏移」的正向一致；App 写入的标签遵循同一约定，外部文件语义不同时不要按其他播放器的习惯去“修正”。
- 单曲偏移：长按播放卡歌词区打开调整对话框。有同名 `.lrc` 时写入 `[offset:]` 标签（不再额外存本机）；没有 `.lrc` 时按「文件路径 + 大小」（无路径时按 MediaStore id）记在本机 `song_lyric_offset`，**文件改名/移动或媒体库重建后会认不出旧记录、丢失该记忆**（写入文件的偏移不受影响）。
- 单曲偏移范围为 ±60 秒（`Lyrics.MAX_OFFSET_MS`），解析外部 `[offset:]` 与读取生效偏移时都夹到该范围。

## 7. 验证要求

- 界面与播放相关改动必须真机验证，至少覆盖：安装启动、冷启动（`am force-stop` 后 `am start`）、本次改动的交互路径、深浅色主题、列表滚动是否掉帧、行高与布局是否变化。
- 设备连接：`adb devices`；安装用 `adb install -r`，签名不一致报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 时先 `adb uninstall`（会清除应用数据）。
- MIUI 等系统：存储权限必须在系统弹窗里点「始终允许」，`pm grant` / `appops` 不足以放开读取，否则扫描结果为 0 首。
- 受系统保护的广播（如 `ACTION_AUDIO_BECOMING_NOISY`）无法用 adb 模拟，只能人工验证，并在提交说明里注明「未自动化验证」。
- 通知栏与锁屏媒体卡片的改动（标题、副标题、进度、按钮）除真机目视外，还要用 `adb shell dumpsys notification --noredact` 与 `adb shell dumpsys media_session` 核对 `android.title` / `android.text` 与元数据标题是否随播放变化；锁屏显示在点亮屏幕后用 `uiautomator dump` 核对文字。
- 验证结论（机型、系统版本、样本数量、具体现象）写进提交说明；无法验证的分支要写明原因。
