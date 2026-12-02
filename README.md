# RLPlayer Android

面向 Android 8.0 及以上的 64 位 ARM 手机、掌机和电视。这个开发快照的版本号是 0.6.6-dev（50），包含新的输出菜单和横屏界面。它还没有完成正式版验收。

## 可以做什么

本地播放、CUE 分轨、同步歌词、PCM 和 DSD 升频、耳机均衡、USB 独占输出，以及 SMB、WebDAV 和 UPnP。USB 和 GPU 功能取决于设备。

手机可通过 RLNet 浏览已配对的 Windows 曲库，控制电脑播放或把歌曲送到手机播放。网盘账号目前由 Windows 端管理，手机不能独立登录网盘。已验收的联调组合是 Android 0.6.5（49）与 Windows 3.6.12。Windows 公开版的协议能力可能不同。

## 在 Windows 上编译

准备 JDK 17，Android SDK Platform 35、Build Tools 35.0.0、NDK 27.0.12077973 和 CMake 3.22.1。设置 JAVA_HOME 和 ANDROID_HOME，选择仅含英文的工程路径。项目内置 Gradle 8.10.2 Wrapper，默认优先使用国内镜像，Gradle 下载文件经过 SHA-256 校验。

在项目根目录的 PowerShell 执行以下命令。它只生成调试包和测试包，不连接手机也不自动播放。

~~~powershell
.\gradlew.bat --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
~~~

编译成功后会显示 BUILD SUCCESSFUL。主程序在 app/build/outputs/apk/debug/app-debug.apk。调试包名为 org.rlplayer.android.dev。不同电脑的调试签名可能不同，请先保护原机数据。测试包包含写入设置和播放音频的检查，请只在单独的测试设备或测试资料中运行。

## 开发和许可

正式包名为 org.rlplayer.android。仓库不含签名密钥和用户数据。开发编号不表示已发布或已通过真机验收。

[Windows 公开项目](https://github.com/okhuoyanyan/RLPlayer2) 提供上游 DSP。安卓版保留了 3.4.0 的移植快照和修改说明，编译不依赖 Windows 源码目录。

- [GPL-3.0-or-later 许可正文](LICENSE) 和 [DSP 来源与修改](app/src/main/cpp/vendor/rlplayer-3.4.0/SOURCE-NOTICE.txt)
- [dr_libs 声明](app/src/main/cpp/vendor/dr_libs/UPSTREAM.txt)
- [网络依赖声明](app/src/main/assets/licenses/network/NOTICE.txt)
- [OPRA 数据署名和许可](app/src/main/assets/headphone-opra/NOTICE.txt)。数据单独使用 CC BY-SA 4.0。
