# 第三方许可与原生依赖

OneTV 组合版本按 [GPL-3.0](COPYING) 分发。原有 [Apache-2.0 许可](LICENSE) 和 [第三方许可](app/src/main/assets/licenses) 随源码保留。

| 组件 | 源码与许可 |
| --- | --- |
| Aerial TV | [上游项目](https://github.com/pengchujin/aerial-tv) · [MIT](app/src/main/assets/licenses/aerial-MIT.txt) |
| LeanCast | [上游源码](https://github.com/addozhang/leancast/tree/73461e70dfcaaee2a1a08b28f6a4569ef8fa4ce1) · [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt)（已移植修改） |
| Conscrypt | [上游源码](https://github.com/google/conscrypt/tree/2.5.3) · [Apache-2.0](app/src/main/assets/licenses/Apache-2.0.txt) |
| 天气城市坐标索引 | [AreaCity-JsSpider-StatsGov](https://github.com/xiangyuecn/AreaCity-JsSpider-StatsGov) · [MIT](app/src/main/assets/licenses/areacity-MIT.txt)（省市区县紧凑索引） |
| AirPlay 镜像 | [上游源码](https://github.com/exgota/android-tv-airplay-receiver/tree/9fccd794e39c2b2caef2659c52df578949cccc82) · [GPL-3.0](app/src/main/assets/licenses/GPL-3.0.txt) · [FairPlay 许可](app/src/main/assets/licenses/java-airplay-lib-LICENSE.txt)（已转写为 Kotlin 并适配 API 19） |
| NextLib | [GPL-3.0](app/src/main/assets/licenses/GPL-3.0.txt) · [源码](native/nextlib-source.tar.gz)，提交 `50eedfd724336ad7c8cd78c2791080c8307f0760` · [FFmpeg 6.0](native/ffmpeg-6.0.tar.gz) |

NextLib 的构建入口为其源码中的 `ffmpeg/setup.sh` 和 Gradle 配置。
