# RLPlayer Android

面向 Android 8.0 及以上的 64 位 ARM 手机、掌机和电视。开发版本号见 [app/build.gradle](app/build.gradle)。公开发布前需要单独完成签名与设备验收。

## 可以做什么

本地播放、CUE 分轨、同步歌词、PCM 和 DSD 升频、耳机均衡、USB 独占输出，以及 SMB、WebDAV 和 UPnP。USB 和 GPU 功能取决于设备。

音乐台的 A–D 组可分别绑定输出设备、调整各声道电平、设置缓冲和切换采样率。传统 4.0、5.1 和 7.1 整数 PCM 在设备支持且未开启双声道处理时可保留声道。音源或 USB 设备无法确认声道顺序时不作多声道直通。音乐台可把已知布局混为双声道。USB 原音直通遇到布局不匹配会停止。

在输出设备页选择“手机接收投放”，填写同一 Wi-Fi 网段中发送设备的 IPv4 地址，再用 Windows RLPlayer 的 UPnP 输出选择 RLPlayer Android。只用于信任的局域网。手机同时使用 VPN 时，歌曲仍经系统默认网络下载，VPN 策略须允许局域网访问。UPnP 无加密，仅核对发送地址，不提供账号身份验证。只接受该设备提供的 HTTP WAV，收完才播放，单曲不超过 512 MiB。切到后台、网络断开、主动关闭或一小时后结束接收，原队列恢复为暂停。手机不开放电脑的 RLNet 配对管理和曲库服务。

音乐台的“批量导出音频”可从当前播放队列选择最多 20 首，按当前组导出 WAV 或 DSF。已完成项保留，同名自动编号。取消后如文件提供方拒绝删除未完成项，请按结果提示检查目标目录。

离线多电平实验将 44.1 / 48 kHz 家族的本地 WAV 转成 6 或 8 位、5 或 7 阶的 RLMULTI v1 文件，支持 ×64 至 ×1024。安卓用固定滤波参数，保留原曲时长，不保留额外滤波尾部。格式兼容 Windows 3.6.12 的校验工具，不保证两端样本完全一致。限输入最多 384 kHz、双声道，单个输出最多 2 GiB。实验文件不能直接播放。

本机录音支持 44.1 / 48 kHz 定时 WAV 和有线耳机低音量监听。监听输出降低约 42 dB。独立 QA 版录音在写入前清零，不能用来判断声音质量。

USB 独占支持 DoP（以 PCM 帧承载原始 DSD）。请在「输出设备」里根据 DAC 说明书确认其 DoP 上限。播放器只列出当前 USB 设备声明的双声道 24 或 32 位载波，播放时再核对实际时钟。每次重连都需要重新启用。已在 AYN Thor 连接 ZiSan UAC2 时实测 DSD64、DSD128、DSD256 的 44.1 kHz 和 48 kHz 两族载波。测试核对了实际提交的双声道数据、USB 完成帧数和 DAC 时钟，并用同载波的普通 PCM 作了对照。DAC 面板的 DSD 指示可用于独立核对接收端的解码模式。

“设置 → 检查更新”可手动填入发布者提供的 HTTPS 清单地址。应用下载后核对包名、版本、文件摘要和签名，再交由 Android 系统安装器确认。

手机可通过 RLNet 浏览已配对的 Windows 曲库，控制电脑播放或把歌曲送到手机播放。已验收的联调组合是 Android 0.6.5（49）与 Windows 3.6.12。Windows 公开版的协议能力可能不同。

“设置 → 管理本机音乐库 → 添加网络目录”提供百度网盘、Emby 和 Navidrome / Subsonic 直连。百度使用 [OpenList 在线授权](https://doc.oplist.org/guide/drivers/baidu)，凭据由 Android Keystore 加密，文件从百度取得。音乐服务器需允许原始文件下载和分段读取。曲目菜单可选择离线缓存。移除目录会移除该目录的缓存和登录信息。

隔离测试在构建时传入 `-PrlpSandbox=true`，应用显示 QA 标识。测试账号与静音样本见 [本地联调工具](tests/network_accounts.py)。模拟服务测试不能证明真实账号、服务器和网络均可用。

百度、115、123、OneDrive 和 Google Drive 的 OpenList 在线授权支持手动粘贴多行结果、JSON、官方结果链接或单独的刷新令牌。115 还需访问令牌。应用在本机解析内容，核对可识别的网盘标记，不打开粘贴的链接。没有网盘标记的令牌请先核对来源。阿里云盘的公共授权受 [OpenList 使用条件](https://doc.oplist.org/guide/drivers/aliyundrive_open) 限制，请使用自己的开放平台应用或连接已挂载阿里云盘的 OpenList 服务器。

百度默认按目录名和文件名快速入库，短时服务错误可自动重试。快速扫描保留旧记录。需要同步移走的歌曲、读取分轨、封面或标签时，请在已添加的目录中选择完整扫描。播放时在内存中预读原始音频。离线缓存需要手动选择。

本机歌曲长按菜单和播放页的更多菜单提供队列编辑与歌词微调。字号适用于整份曲库，时间偏移按曲目保存。音乐台的均衡器可在 16 个独立位置保存参数，再载入 A–D 任一组。加载会保留该组其他设置。

音乐台的高级设置支持老录音降噪、低音量等响度补偿、耳机响应、交叉馈送和插值峰值保护。峰值保护在试听时扫描开头 10 秒，在导出时扫描全曲，最多降低 3 dB。耳机响应用与歌曲采样率相同的 WAV。

手机本地原文件支持批量写回四项标签。每批最多 50 首，写回前检查音频数据和封面并保留恢复副本。

本机曲目资料提供离线音质分析、同曲对齐比较、古典作品录音查询和可撤销的标签整理。歌词可在本机标注读音和繁简。除了日语假名，文字转换需要 Android 10 或更新版本。在线资料可按来源停用。AI 资料整理只在用户确认后向所选服务发送四项标签。诊断报告可在手机上预览和手动分享。

## 在 Windows 上编译

准备 JDK 17，Android SDK Platform 35、Build Tools 35.0.0、NDK 27.0.12077973 和 CMake 3.22.1。设置 JAVA_HOME 和 ANDROID_HOME，选择仅含英文的工程路径。项目内置 Gradle 8.10.2 Wrapper，默认优先使用国内镜像，Gradle 下载文件经过 SHA-256 校验。

完整构建还需 Go 1.27.3、Python 3.12 或以上版本、Git 和能运行 gcc.exe 的 MinGW 工具链。将 MSYS2 的 usr/bin 目录设置为 RLP_MSYS_BIN，确保其中有 sh.exe、make.exe。音频组件只编译本地封装和编解码器，禁用网络协议。在项目根目录的 PowerShell 执行以下命令。它只生成调试包和测试包，不连接手机也不自动播放。

~~~powershell
New-Item -ItemType Directory -Force -Path .tools | Out-Null
if (!(Test-Path .tools\ffmpeg-9.0.tar.xz)) {
    curl.exe -fsSL --retry 3 -o .tools\ffmpeg-9.0.tar.xz https://ffmpeg.org/releases/ffmpeg-9.0.tar.xz
    if ($LASTEXITCODE -ne 0) { throw "FFmpeg 下载失败" }
}
python -B tools\build_audio.py .tools\ffmpeg-9.0.tar.xz
if ($LASTEXITCODE -ne 0) { throw "编解码库构建失败" }
python -B tools\build_openlist.py
if ($LASTEXITCODE -ne 0) { throw "OpenList 构建失败" }
.\gradlew.bat --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
~~~

Go 编译产物和依赖许可保存在项目的 .tools 目录。修改 cloudcore 后重新运行 build_openlist.py。音频组件是必需的，可用 SHA-256 与脚本一致的本地 FFmpeg 源码包离线构建。

“其他网盘”提供 115、123、OneDrive 和 Google Drive 的 OpenList 在线授权，以及部分网盘自有应用的官方接口。阿里云盘、夸克、天翼云盘和中国移动云盘需要自己的开放平台权限或已有的 OpenList 服务器。迅雷云盘仅支持连接已挂载的服务器。驱动已经编译不代表各家的真实账号均已通过测试。

编译成功后会显示 BUILD SUCCESSFUL。主程序在 app/build/outputs/apk/debug/app-debug.apk。调试包名为 org.rlplayer.android.dev。不同电脑的调试签名可能不同，请先保护原机数据。测试包包含写入设置和播放音频的检查，请只在单独的测试设备或测试资料中运行。

## 开发和许可

正式包名为 org.rlplayer.android。仓库不含签名密钥和用户数据。开发编号不表示已发布或已通过真机验收。

[Windows 公开项目](https://github.com/okhuoyanyan/RLPlayer2) 提供上游 DSP。安卓版保留了 3.4.0 的移植快照和 3.6.12 的音频分析、光盘目录读取代码及修改说明，编译不依赖 Windows 源码目录。

- [GPL-3.0-or-later 许可正文](LICENSE) 和 [DSP 来源与修改](app/src/main/cpp/vendor/rlplayer-3.4.0/SOURCE-NOTICE.txt)
- [Monkey’s Audio 13.51 来源和三条款 BSD 许可](app/src/main/assets/licenses/mac/NOTICE.txt)
- [日语词典及 Kuromoji 声明](app/src/main/assets/licenses/kuromoji/NOTICE.txt)
- [FFmpeg 音频库构建配置](tools/build_audio.py)。FFmpeg 以 LGPL-2.1-or-later 静态链接到 `librlplayer_dsp.so`。分发 APK 时随附对应的 FFmpeg 9.0 源码包以及同一版本的项目源码、许可和构建脚本。
- [dr_libs 声明](app/src/main/cpp/vendor/dr_libs/UPSTREAM.txt)
- [网络与安装包签名验证依赖声明](app/src/main/assets/licenses/network/NOTICE.txt)
- [OpenList 组件与安卓修改](cloudcore/NOTICE.txt) 和 [AGPL-3.0 许可](cloudcore/LICENSE)。含该组件的安装包应随附对应源码及许可。
- [OPRA 数据署名和许可](app/src/main/assets/headphone-opra/NOTICE.txt)。数据单独使用 CC BY-SA 4.0。

本地文件或目录可以导入未加密的 SACD 和 DVD-Audio 镜像。SACD 双声道与多声道分开列出。首次打开时解出所选单曲，最多保留两首缓存，单曲解码上限 2 GiB。DSD 原始信号与 DST 压缩 DFF 均可读取。DVD-A LPCM 解包代码依据 FFmpeg 的 LGPL-2.1-or-later 许可，原始声明保留在 dvd_audio.h。

### FFmpeg 重链接

在干净检出中按 Windows 构建步骤准备工具和 OpenList。使用随 APK 提供的 FFmpeg 9.0 源码重现原构建。若要重链接修改后的 FFmpeg，保留原版配置参数，打包时将源码置于归档中的 `ffmpeg-9.0/` 目录，并将归档的 SHA-256 写入本地 `tools/build_audio.py` 的 `SHA`。在仓库根目录执行下列命令，Gradle 会将新生成的静态库链接进 `librlplayer_dsp.so`，并生成可用自己的密钥签名的 APK。

~~~powershell
$ffmpegSource = Read-Host "请输入 FFmpeg 源码归档的完整路径"
python -B tools\build_audio.py "$ffmpegSource"
if ($LASTEXITCODE -ne 0) { throw "编解码库构建失败" }
.\gradlew.bat --no-daemon :app:assembleRelease
~~~

### 生成更新清单

使用已签名的正式 APK，并从已发布的可信安装包或发布记录取得签名证书 SHA-256 指纹。在项目根目录执行以下命令，脚本会在 APK 同目录新建 `android.json`。

~~~powershell
$releaseApk = Read-Host "请输入已签名正式 APK 的完整路径"
$releaseCert = Read-Host "请输入已发布签名证书的 SHA-256 指纹"
python -B tools\update_manifest.py "$releaseApk" --release-cert-sha256 "$releaseCert"
~~~

把清单与 APK 放在同一个 GitHub Release，向用户提供该标签下的 `android.json` HTTPS 下载地址。内部调试包使用 `--test-package` 单独生成清单，包名必须与已安装的调试版本一致。
