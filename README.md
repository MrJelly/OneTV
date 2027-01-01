# OneTV

面向 Android 电视、盒子和投影仪的桌面，支持自定义直播、浏览器、无线投屏和手机控制。

[下载最新版](https://github.com/MrJelly/OneTV/releases/latest) · [更新日志](CHANGELOG.md) · [反馈问题](https://github.com/MrJelly/OneTV/issues)

界面效果图：

| 首页 | 设置 | 直播源设置 |
| --- | --- | --- |
| ![首页](docs/screenshots/home.png) | ![设置](docs/screenshots/settings.png) | ![直播源设置](docs/screenshots/live-setup.png) |

## 功能

- 桌面接管、开机启动、应用排序与文件夹、自定义壁纸
- 自定义节目单直播和频道收藏
- 网页浏览、视频全屏播放和进度控制
- 无线投屏：DLNA 与 AirPlay 接收，手机视频投到电视播放
- 手机扫码遥控、应用管理和局域网文件传输

## 安装

支持 Android 4.4 及以上。32 位设备选 ARMv7，64 位设备选 ARM64，不确定时选通用包。桌面接管需在「设置 → 桌面应用」按设备提示授权。

详细安装、ADB 开启与桌面还原见 [安装、ADB 与还原指南](docs/devices/install.md)，设备适配见 [机型兼容表](docs/devices/compatibility.md)，欢迎提交[机型适配反馈](https://github.com/MrJelly/OneTV/issues/new?template=device-report.yml)。

## 构建与许可

使用 JDK 17 和 Android SDK 35，运行 `./gradlew :app:assembleDebug`。Windows 使用 `gradlew.bat`。

[GPL-3.0](COPYING) · [第三方许可与原生依赖](SOURCE.md)
