# MusicCloud Lite

给小屏 Android 音乐播放器设计的 MusicCloud 客户端。支持在线选音质，也可以连上 Wi-Fi，把原声文件缓存到 microSD 卡，出门后离线收听。

**Android 8.0 及以上 · 1.1.3 预发布版 · APK 约 664 KiB**

[下载 APK](https://github.com/zsy2009/MusicCloudLite/releases/download/v1.1.3/MusicCloudLite-1.1.3-release.apk) · [版本说明与 SHA-256 校验文件](https://github.com/zsy2009/MusicCloudLite/releases/tag/v1.1.3)

| 曲库 | 同步歌词 | 离线缓存 |
| --- | --- | --- |
| ![曲库](docs/screenshots/home.png) | ![同步歌词](docs/screenshots/player_420dpi_lyrics.png) | ![离线缓存](docs/screenshots/cache.png) |

界面预览使用 Robolectric 渲染和模拟数据。

## 开始使用

1. 从 [v1.1.3 发布页](https://github.com/zsy2009/MusicCloudLite/releases/tag/v1.1.3) 下载 `MusicCloudLite-1.1.3-release.apk`。
2. 使用已有的 MusicCloud 账号登录。此安装包连接 `https://music.yuzusoft.cn/`，不含曲库或账号。
3. 在缓存设置中选择应用目录或 SD 卡上的专用文件夹。建议与个人音乐收藏分开存放。
4. 在播放页选择在线音质，或点击缓存。离线缓存使用服务器提供的原声文件，只在 Wi-Fi 下下载。

在线可选音质取决于曲目和服务器。播放器支持同步歌词和系统媒体按键。实体键映射与熄屏行为需要在具体设备上验证。

## 升级提示

1.1.3 改进了自选目录的文件保护。清空缓存时，缺少历史校验信息的旧文件会保留在磁盘上，应用仅移除相应记录并提示文件名。这些文件仍占用存储空间。

## 从源码构建

项目使用 Java、Android 平台控件、SQLite 和 Media3 ExoPlayer。请准备 JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0。用 Android Studio 打开工程，或设置 `ANDROID_HOME` 后执行以下命令。Windows 下将 `./gradlew` 换成 `.\gradlew.bat`。

```sh
./gradlew :app:assembleDebug
```

调试包位于 `app/build/outputs/apk/debug/`。如果有自己的兼容服务，可以在构建时指定站点根地址。

```sh
./gradlew :app:assembleDebug -PmusiccloudLiteApiBaseUrl=https://music.example.org/
```

Release 构建要求 HTTPS。仓库不包含签名密钥，未配置签名时 `:app:assembleRelease` 生成未签名 APK。

## 本地测试

模拟服务使用本地合成的测试音和示例数据。准备 Python 3.10+、Pillow 和 FFmpeg，先生成测试资源并运行本地服务。

```sh
python tools/make_mock_assets.py
python tools/mock_server.py --host 127.0.0.1 --port 18080 --throttle-ms 5
```

在另一个终端运行下面两轮测试。端口 18081 用于独立的协议测试，运行时请保持此端口空闲。

```sh
./gradlew :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/
./gradlew :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18081/
```

1.1.3 两轮自动化测试合计通过 139 个不同用例。真实 Android 9 播放器上的安装升级、SD 卡、实体键和续航还需实测。

## 试用反馈

请注明设备型号、Android 版本、存储位置和复现步骤。尤其欢迎反馈熄屏切歌、断网播放、SD 卡重挂载以及连续播放的表现。请勿提交密码、登录凭据或个人音频文件。