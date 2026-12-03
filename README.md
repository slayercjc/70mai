# 70迈视频管家

通过 FTP 从 70迈智能后视镜批量下载录像到手机，也支持把手机文件上传到后视镜。解决小米手机升级澎湃 OS 后连后视镜热点"无法上网"、以及 ES 文件管理器操作繁琐的问题。

## 功能

- **手机端「70迈视频管家」**
  - 自动扫描后视镜 IP（覆盖 `10.x`、`192.168.50.x` 等网段，探测 `3721 / 2121 / 21`），也支持手动填写
  - 从 FTP 根目录浏览任意文件夹，或一键递归查找当前目录下的视频（含 `.ts`）
  - 任意文件均可勾选下载：后台下载、通知栏进度、断点续传、历史地址
  - 图片/视频下载后自动存入手机相册（DCIM/Pictures），其他文件存入 `下载/70迈视频管家/日期/`
  - 文件列表支持图片/视频缩略图预览（零第三方依赖，独立连接取帧）
  - 「搜子目录视频」递归查找当前文件夹及子文件夹的录像；「全选文件」勾选本页所有文件
  - 上传手机文件到当前目录：系统文件选择器多选、后台上传、进度通知、完成后自动刷新
  - Material Design 3 风格界面：渐变头部、卡片分区、圆角控件

- **后视镜端「70迈FTP服务端」**
  - 开机自启 + 网络恢复触发 + 前台服务保活，无需每次手动开 FTP
  - 默认端口 `3721`，可改（范围 `1024~65535`），改后自动保存
  - 界面显示本机 IP、端口、真实服务状态，失败原因红字提示
  - FTP 根映射到 `/storage`，可浏览内部存储与 SD 卡（如 `/sdcard1/DCIM/Camera/front/`）
  - 支持 `STOR` 上传命令（`REST` 断点追加、父目录自动创建、路径越界防护）
  - 纯 `java.net/java.io` 实现，无第三方库，兼容 Android 4.4（API 19）+

## 下载安装

从 [Releases](https://github.com/slayercjc/70mai/releases) 页面下载最新版本（[v1.0.0 直链](https://github.com/slayercjc/70mai/releases/tag/v1.0.0)）：

| APK | 安装到 | 说明 |
| --- | --- | --- |
| [70mai-ftp-server-v1.0.apk](https://github.com/slayercjc/70mai/releases/download/v1.0.0/70mai-ftp-server-v1.0.apk) | 后视镜 / 雷电模拟器 | FTP 服务端，需最新版才支持上传 |
| [70mai-video-manager-v1.0.apk](https://github.com/slayercjc/70mai/releases/download/v1.0.0/70mai-video-manager-v1.0.apk) | 手机 | 视频管家客户端 |

> 也可以从 [Actions](https://github.com/slayercjc/70mai/actions) 最新绿色运行的 Artifacts 下载（需登录 GitHub，artifact 为 zip，解压取 APK）。

## 快速开始

1. **网络**：手机开热点，后视镜 WiFi 连入（反向不行——后视镜开热点时手机可能显示"无法访问互联网"）
2. **后视镜端**：安装 FTP 服务端 APK，打开一次 APP，点「启动 FTP 服务」直到显示"运行中 ✓"。Android 5.1 等版本静态注册开机自启，装一次即可，无需手动授权
3. **手机端**：安装 `70mai-video-grabber.apk`，打开后点「扫描网段」自动发现设备，或手动填后视镜 FTP APP 显示的 IP + 端口（默认 3721）
4. 点「连接并浏览」→ 进入目录 → 勾选文件 → 点「下载选中」
5. 下载的录像/照片自动进手机相册；其他文件在 `下载/70迈视频管家/日期/`。浏览时图片视频会显示缩略图

### 上传文件到后视镜

在浏览页先进入目标目录 → 点「上传文件到此目录」→ 选择手机文件（可多选）→ 后台上传，同名文件直接覆盖。**上传需后视镜端为支持 `STOR` 的新版服务端**。

### 两条后端路线（二选一）

- **路线 A（推荐）**：用本仓库的自研 FTP 服务端 APP，开机自动开 FTP，免 ES 操作
- **路线 B**：继续用 ES 文件管理器——后视镜 ES →「PC 网络功能 / 远程管理」→ 开启 FTP（老版默认 3721，地址多为 `10.` 开头），手机端照常连接

两个后端不能同时占用同一端口。都要装的话，把自研后端端口改成 `3722`，手机端也填 `3722`。

## 后视镜端安装说明

本 APP 要求 Android 4.4（API 19）+。安装方式按可行性排序：

1. **ADB**（最稳）：后视镜开启 USB 调试 → USB 连电脑 → `adb install ftpserver-debug.apk`
2. **U 盘 / 文件管理器**：把 APK 拷进 U 盘，插后视镜后点击安装（需开启"未知来源"）
3. **系统自带工具**：部分 70迈系统有"安装本地应用"入口，选 APK 即可

装完**必须手动打开一次** APP 以注册开机广播，否则重启后不会自启。

## 常见问题

**连接失败？** 按顺序检查：① 后视镜 FTP 服务显示"运行中"；② IP 用后视镜 APP 当前显示的（每次连热点都可能变）；③ 端口默认 3721（改过就填改后的）；④ 账号保持匿名；⑤ 手机与后视镜在同一网段。

**报 `setSoTimeout on a null object reference`？** 这是旧版客户端的 bug（连接前调用了 `setSoTimeout`，此时 socket 尚未建立），已修复，重装最新版手机端 APK 即可。

**重启后 FTP 没自动开？** 确认装完手动打开过一次 APP。Android 5.1 及更早版本通过静态注册开机自启，通常装一次即可；个别定制系统若清理自启，可在系统设置→应用→本 APP 里允许自启动/后台运行。

**看不到 SD 卡录像？** FTP 根为 `/storage`，从 `/` 进入 `sdcard1` 目录即可看到 `DCIM/Camera/front/` 下的 `.ts` 录像；新版已修复旧版把 SD 卡路径错误映射到内部存储的问题，需重装最新版服务端 APK。

**扫描不到设备？** 确认手机开了热点且后视镜已连入；都扫不到就手动填 IP + 端口。

**下载中断？** 重新连上后再次勾选同一文件，会自动断点续传。

**雷电模拟器测试**：网络设置开「网络桥接模式」，桥接网卡要选手机连的那个 WiFi 对应的无线网卡（不要选有线/虚拟网卡），关代理，确认模拟器 IP 与手机同网段；关闭 ES 的 FTP 避免端口冲突；Windows 防火墙需放行 TCP 3721 入站。以服务端 APP 显示的 IP 为准。

## 技术栈

- **手机端**：Kotlin + Coroutines + AppCompat + Apache Commons Net（`PASV` / `REST` / `SIZE` / `LIST`），minSdk 24，targetSdk 34；MediaStore 保存下载文件
- **服务端**：纯 Java 核心的轻量 FTP Server（`USER PASS SYST FEAT OPTS TYPE PWD CWD CDUP PASV EPSV LIST NLST RETR STOR REST SIZE MDTM NOOP QUIT`），minSdk 19，targetSdk 28；不用 AndroidX/协程/java.time

## 自行编译

用 Android Studio 打开本项目，Gradle JDK 选 JDK 17，Sync 后编译：

- 手机端：`app/build/outputs/apk/debug/app-debug.apk`
- 服务端：`ftpserver/build/outputs/apk/debug/ftpserver-debug.apk`

或 `git push` 触发 GitHub Actions 云编译（`.github/workflows/build-apk.yml`），在 Actions 运行的 Artifacts 下载。

详细使用说明见 [使用说明.txt](使用说明.txt)。
