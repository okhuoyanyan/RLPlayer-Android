# RLPlayer Android

RLPlayer 是一款面向 Android 手机、掌机和电视的音乐播放器。你可以把本地文件、网盘和家里的音乐服务器放进同一套曲库，用手机直接听，也可以接 USB DAC（外置解码器）按音源规格播放。安卓版与 Windows 版采用 **GPL-3.0-or-later** 开源协议。[许可证](LICENSE) · [Windows 版](https://github.com/okhuoyanyan/RLPlayer2)

**当前开发预览版为 0.8.10-dev（构建 71）**，适用于 **Android 8.0 及以上、64 位 ARM（arm64-v8a）** 的设备。[下载手机安装包](https://github.com/okhuoyanyan/RLPlayer-Android/releases/download/v0.8.10-dev-build71/RLPlayer-Android-0.8.10-dev-build71-debug.apk) · [本版发布说明](https://github.com/okhuoyanyan/RLPlayer-Android/releases/tag/v0.8.10-dev-build71) · [全部版本](https://github.com/okhuoyanyan/RLPlayer-Android/releases)

## 安装与第一次播放

1. 在手机上下载上方的主安装包，打开 APK，按 Android 的提示完成安装。本版沿用开发签名，包名为 `org.rlplayer.android.dev`。文件名含 `-tests.apk` 的附件是开发者用的真机测试工具。
2. 打开 RLPlayer，在空曲库点「添加本机音乐」，或进入「设置 → 管理本机音乐库」。选「添加音乐文件」可导入单曲，选「授权新的音乐文件夹」可扫描整份目录。把 CUE 曲目表和整轨音频放在同一目录，播放器会按曲目分轨。
3. 在曲库点一首歌即可播放。接入外置解码器后，在「输出设备」选中 DAC，按系统提示授予 USB 权限，再选择 USB 独占和需要的输出模式。

已有开发版可用同签名 APK 覆盖升级。构建 69 升级到 71 已在 AYN Thor 上验证，升级前后抽查范围内的 81 份数据库与偏好文件摘要全部一致。「设置 → 检查更新」支持手动填写发布者提供的 HTTPS 清单地址，安装前核对包名、版本、文件摘要和签名。[构建 71 更新清单](https://github.com/okhuoyanyan/RLPlayer-Android/releases/download/v0.8.10-dev-build71/android.json)

## 播放与曲库

| 用途 | 安卓版支持的操作 |
| --- | --- |
| 本地音乐 | 播放 FLAC、WAV、ALAC、APE 等格式，读取 CUE、DSF、DFF 及未加密的 SACD / DVD-Audio 镜像。SACD 的双声道和多声道曲目分开显示。 |
| 网络音乐 | 接入百度网盘、SMB、WebDAV、Emby、Navidrome / Subsonic。在曲目菜单中可选择离线缓存。 |
| 播放与调音 | PCM 和 DSD 升频、耳机均衡、声道电平、交叉馈送、低音量等响度补偿和峰值保护。音乐台的 A–D 组可分别绑定设备和设置。 |
| 歌词与资料 | 查看同步歌词，按曲目调时间偏移，添加读音和繁简转换。支持离线音质分析、同曲对齐比较、录音资料查询和标签整理。 |
| 电脑联动 | 用 RLNet 浏览已配对的 Windows 曲库、遥控电脑播放或把歌曲送到手机。手机也可在局域网接收 Windows 版通过 UPnP 发送的 WAV。 |
| 导出与录音 | 从当前队列选择最多 20 首，按音乐台设置导出 WAV 或 DSF。支持本机 44.1 / 48 kHz 定时 WAV 录音。 |

### 网络曲库怎样接入

在「设置 → 管理本机音乐库 → 添加网络目录」选择来源。百度网盘使用 OpenList 在线授权，凭据由 Android Keystore 加密保护，音频从百度取得。实测一次冷扫描识别了 **23,409 首**，另验证了整首在线 FLAC 播放、跳转和离线缓存播放。[OpenList 百度网盘授权说明](https://doc.oplist.org/guide/drivers/baidu)

百度默认按目录名和文件名快速入库，临时服务错误会重试。要同步已移动的歌曲、读取封面、标签或 CUE 分轨，请在已添加的目录中选择完整扫描。移除网络目录时，对应缓存和登录信息也会移除。Emby 和 Navidrome / Subsonic 服务器需要允许原始文件下载和分段读取。

<details>
<summary>其他网盘、电脑遥控和 UPnP 接收</summary>

115、123、OneDrive 和 Google Drive 可使用 OpenList 在线授权。手机可解析多行授权结果、JSON、官方结果链接或单独的刷新令牌。115 同时需要访问令牌。阿里云盘、夸克、天翼云盘和中国移动云盘需要相应的开放平台权限或已挂载的 OpenList 服务器。迅雷使用已挂载的服务器。各网盘的授权条件不同，本版公开的真实账号验收覆盖百度网盘。[阿里云盘 OpenList 驱动说明](https://doc.oplist.org/guide/drivers/aliyundrive_open)

RLNet 已验证过的联调组合是 Android 0.6.5（构建 49）与 Windows 3.6.12。连接其他 Windows 版本时，可用功能取决于双方支持的协议。

要接收 UPnP 投放，在手机「输出设备」选择「手机接收投放」，填写同一 Wi-Fi 网段内发送设备的 IPv4 地址，再从 Windows RLPlayer 选择 RLPlayer Android。接收端按地址识别发送方，通过 HTTP 接收 WAV，单曲上限 512 MiB，收完后开始播放。请使用信任的局域网。启用 VPN 时需要允许局域网访问。切到后台、网络断开、主动关闭或满一小时后会结束接收，原队列恢复为暂停。

</details>

### USB DAC 与 DoP 实测

USB 独占可直接向 DAC 发送音频。DoP 将原始 DSD 数据封装进带标记的 PCM 帧。请按 DAC 说明书在「输出设备」确认支持的最高 DoP 档位，每次重新连接后再启用。播放器只列出当前 USB 设备报告的双声道 24 / 32 位载波，播放时回读实际时钟。

构建 71 在 **AYN Thor + ZiSan UAC2** 上验证了以下双声道输出。表内数字是 USB 载波频率。

| DSD 档位 | 44.1 kHz 家族 | 48 kHz 家族 |
| --- | ---: | ---: |
| DSD64 | 176.4 kHz | 192 kHz |
| DSD128 | 352.8 kHz | 384 kHz |
| DSD256 | 705.6 kHz | 768 kHz |

两个 DSD256 档位各连续播放 150 秒。六档直读 DSF 加上一组 WAV 转 DSD64 共完成 **257,608,800 个 DoP 媒体帧**，USB 传输错误、供给中断和 DoP 标记错误均为零。另做了同载波的普通 PCM 对照。此次验证覆盖手机送出的数据、DAC 时钟回读和 USB 完成帧数。DAC 芯片内部的 DSD 解码模式仍缺少独立读数。

4.0、5.1 和 7.1 整数 PCM 已做软件回放验证。直通需要音源和输出端均可确认声道顺序，并关闭双声道处理。也可在音乐台选择混为双声道。

<details>
<summary>镜像读取、离线处理与资料编辑</summary>

- **镜像与分轨**。从本地文件或目录导入未加密的 SACD 和 DVD-Audio 镜像。首次打开时提取所选曲目，最多缓存两首，单曲解码上限 2 GiB。可读取原始 DSD 和 DST 压缩的 DFF。
- **音乐台**。均衡器有 16 个参数保存位置，可载入 A–D 任一组。高级设置提供老录音降噪、耳机响应和插值峰值保护。耳机响应用与歌曲采样率相同的 WAV。峰值保护在试听时扫描开头 10 秒，导出时扫描全曲，最多降低 3 dB。批量导出会保留已完成项，同名自动编号。
- **离线多电平实验**。可将双声道、最高 384 kHz 的本地 WAV 转成 6 或 8 位、5 或 7 阶的 RLMULTI v1 文件，倍率为 ×64 至 ×1024。安卓采用固定滤波参数并保留原曲时长，单个输出最多 2 GiB。结果供 Windows 3.6.12 校验工具分析。
- **录音监听**。有线耳机监听降低约 42 dB。隔离 QA 版的录音在写入前清零，用于测试录音流程。
- **标签与歌词**。本地原文件每批最多选 50 首写回四项标签，写回前检查音频数据和封面并保留恢复副本。歌词字号适用于整份曲库，时间偏移按曲目保存。除日语假名外，文字转换需要 Android 10 或更新版本。在线元数据来源可逐项停用，AI 资料整理在用户确认后向所选服务发送四项标签。

</details>

## 从源码构建

Windows 构建使用 JDK 17、Android SDK Platform 35、Build Tools 35.0.0、NDK 27.0.12077973、CMake 3.22.1、Go 1.27.3 和 Python 3.12 或更高版本。准备 Git、带 `gcc.exe` 的 MinGW，以及提供 `sh.exe`、`make.exe` 的 MSYS2。将 `JAVA_HOME`、`ANDROID_HOME`、`RLP_MSYS_BIN` 分别指向 JDK、Android SDK 和 MSYS2 的 `usr\bin`。在英文路径下检出源码后，从仓库根目录运行以下 PowerShell 命令。

~~~powershell
New-Item -ItemType Directory -Force -Path .tools | Out-Null
if (!(Test-Path -LiteralPath .tools\ffmpeg-9.0.tar.xz)) {
    curl.exe -fL --retry 3 -o .tools\ffmpeg-9.0.tar.xz "https://github.com/okhuoyanyan/RLPlayer-Android/releases/download/v0.8.10-dev-build71/ffmpeg-9.0.tar.xz"
    if ($LASTEXITCODE -ne 0) { throw "FFmpeg 源码下载失败" }
}
python -B tools\build_audio.py .tools\ffmpeg-9.0.tar.xz
if ($LASTEXITCODE -ne 0) { throw "音频库构建失败" }
python -B tools\build_openlist.py
if ($LASTEXITCODE -ne 0) { throw "OpenList 组件构建失败" }
.\gradlew.bat --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
if ($LASTEXITCODE -ne 0) { throw "安卓构建失败" }
~~~

成功时 Gradle 显示 `BUILD SUCCESSFUL`。手机主程序在 `app/build/outputs/apk/debug/app-debug.apk`，测试包在 `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk`。本地调试包的签名取决于构建机。要并排安装独立的 QA 应用，可在 Gradle 命令中加入 `-PrlpSandbox=true`，包名为 `org.rlplayer.android.qa`。仓库同时提供 Linux 构建流程和使用合成音源的测试工具。[GitHub Actions 构建流程](.github/workflows/android.yml) · [本地联调工具](tests/network_accounts.py)

## 开源协议与对应源码

RLPlayer 与移植的上游 DSP 使用 **GNU GPL 第 3 版或任何后续版本**。第三方代码、词典和数据保留各自的许可和署名。每个安装包对应的项目源码、FFmpeg 源码和 SHA-256 校验清单都在同一版本的 Release 附件中。[项目许可证](LICENSE) · [本版源码与附件](https://github.com/okhuoyanyan/RLPlayer-Android/releases/tag/v0.8.10-dev-build71)

| 组件 | 许可与来源 |
| --- | --- |
| RLPlayer DSP | 源码包含 Windows 3.4.0 的 DSP 移植，以及 3.6.12 的音频分析和光盘镜像读取代码。可独立构建安卓版。[DSP 移植说明](app/src/main/cpp/vendor/rlplayer-3.4.0/SOURCE-NOTICE.txt) · [3.6.12 源码目录](app/src/main/cpp/vendor/rlplayer-3.6.12) |
| FFmpeg 9.0 | 音频库按 LGPL-2.1-or-later 静态链接进 `librlplayer_dsp.so`。DVD-Audio LPCM 解包保留 FFmpeg 原始声明。[构建配置](tools/build_audio.py) · [DVD-Audio 源文件](app/src/main/cpp/vendor/rlplayer-3.6.12/audio/dvd_audio.h) |
| OpenList | 安卓桥接、驱动和对应源码包含在 `cloudcore` 中，按 AGPL-3.0 提供。[组件来源与修改](cloudcore/NOTICE.txt) · [组件许可证](cloudcore/LICENSE) |
| 耳机目录 OPRA | 数据和分组版按 CC BY-SA 4.0 提供，保留测量作者署名。[OPRA 声明](app/src/main/assets/headphone-opra/NOTICE.txt) |
| 其他依赖 | [Monkey’s Audio](app/src/main/assets/licenses/mac/NOTICE.txt) · [Kuromoji 及日语词典](app/src/main/assets/licenses/kuromoji/NOTICE.txt) · [dr_libs](app/src/main/cpp/vendor/dr_libs/UPSTREAM.txt) · [网络和签名验证组件](app/src/main/assets/licenses/network/NOTICE.txt) |

<details>
<summary>重链接修改过的 FFmpeg、生成正式包更新清单</summary>

在干净检出中按上面的 Windows 步骤准备工具和 OpenList。要重链接修改后的 FFmpeg，请保留原版配置参数，将源码放在归档中的 `ffmpeg-9.0/` 目录，并在本地 `tools/build_audio.py` 中将 `SHA` 设置为新归档的 SHA-256。下列命令会生成可用自己的密钥签名的 APK。

~~~powershell
$ffmpegSource = Read-Host "请输入 FFmpeg 源码归档的完整路径"
python -B tools\build_audio.py "$ffmpegSource"
if ($LASTEXITCODE -ne 0) { throw "编解码库构建失败" }
.\gradlew.bat --no-daemon :app:assembleRelease
~~~

正式包的包名为 `org.rlplayer.android`。准备好已签名安装包和已发布的签名证书 SHA-256 指纹后，可在 APK 同目录生成 `android.json`。

~~~powershell
$releaseApk = Read-Host "请输入已签名正式 APK 的完整路径"
$releaseCert = Read-Host "请输入已发布签名证书的 SHA-256 指纹"
python -B tools\update_manifest.py "$releaseApk" --release-cert-sha256 "$releaseCert"
~~~

将清单与 APK 放在同一 Release。开发包可用 `--test-package` 生成各自的清单。

</details>
