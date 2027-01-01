# 第三方许可与原生依赖

OneTV 组合版本按 [GPL-3.0](COPYING) 分发。原有 [Apache-2.0 许可](LICENSE) 和 [第三方许可](app/src/main/assets/licenses) 随源码保留。

| 组件 | 源码与许可 |
| --- | --- |
| Aerial TV | [上游项目](https://github.com/pengchujin/aerial-tv) · [PatchWall 桌面入口问题与处理依据](https://github.com/pengchujin/aerial-tv/commit/14c5e6933030780ec928121385da2bfe82cb866b) · [MIT](app/src/main/assets/licenses/aerial-MIT.txt) |
| LeanCast | [上游源码](https://github.com/addozhang/leancast/tree/73461e70dfcaaee2a1a08b28f6a4569ef8fa4ce1) · [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt)（已移植修改） |
| Conscrypt | [上游源码](https://github.com/google/conscrypt/tree/2.5.3) · [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| 天气城市坐标索引 | [AreaCity-JsSpider-StatsGov](https://github.com/xiangyuecn/AreaCity-JsSpider-StatsGov) · [MIT](app/src/main/assets/licenses/areacity-MIT.txt)（省市区县紧凑索引） |
| AirPlay 镜像 | [上游源码](https://github.com/exgota/android-tv-airplay-receiver/tree/9fccd794e39c2b2caef2659c52df578949cccc82) · [GPL-3.0](app/src/main/assets/licenses/GPL-3.0.txt) · [FairPlay 许可](app/src/main/assets/licenses/java-airplay-lib-LICENSE.txt)（已转写为 Kotlin 并适配 API 19） |
| NextLib | [GPL-3.0](app/src/main/assets/licenses/GPL-3.0.txt) · [源码](native/nextlib-source.tar.gz)，提交 `50eedfd724336ad7c8cd78c2791080c8307f0760` · [FFmpeg 6.0](native/ffmpeg-6.0.tar.gz) |
| libvpx 1.13.0 | [源码](native/libvpx-1.13.0.tar.gz) · [许可](app/src/main/assets/licenses/libvpx-LICENSE.txt) · [专利声明](app/src/main/assets/licenses/libvpx-PATENTS.txt) · [作者](app/src/main/assets/licenses/libvpx-AUTHORS.txt) |

标准版保留 NextLib v0.8.2 的类、资源和 ARMv7 动态库。ARM64 解码库由本项目使用上述源码重建。参见[重建步骤与输入文件](native/README.md)、[构建脚本](scripts/build-arm64-decoder.sh)和 [FFmpeg 许可文本](app/src/main/assets/licenses/LGPL-3.0.txt)。
