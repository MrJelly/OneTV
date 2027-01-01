# OneTV 的 ARM64 解码库

标准版继续使用 NextLib media3ext v0.8.2 的类、资源和 ARMv7 动态库。构建任务 `mergeDecoder` 从 `nextlib-arm64-v8a.zip` 装入同一接口的 5 个 ARM64 动态库。Android 4.4 精简版和现代 ARMv7 单架构版保持各自原有依赖。自定义解码器试验参数保持可用。

## 从源码重建

使用 Android NDK 28.2.13676358、Bash、make、tar 和 Python 3。在项目根目录设置 `ANDROID_NDK_HOME` 或安装 NDK 到 `$ANDROID_HOME/ndk/28.2.13676358`。Windows 使用 Git Bash，必要时用 `PYTHON` 指定 Python 可执行文件。运行下列命令。

```sh
bash scripts/build-arm64-decoder.sh
```

脚本会先验证三个源码包的 SHA-256，再为 Android API 21 的 arm64-v8a 构建。生成文件位于日志末尾打印的独立 build 子目录中。更新前应核对 21 个解码器、15 个 JNI 入口和库的依赖关系。将确认过的 ZIP 放到本目录后，重新构建应用并用 `python3 scripts/verify-apks.py` 检查安装包。ARM64 每个 PT_LOAD 都需要满足 16 KB 对齐。

## 来源与许可

- [NextLib](https://github.com/anilbeesetti/nextlib) 的原始源码包为 `nextlib-source.tar.gz`，本项目使用其中的 media3ext JNI 源码。
- [FFmpeg 6.0](https://ffmpeg.org/releases/) 由 `ffmpeg-6.0.tar.gz` 提供，启用 version3，未启用 GPL 或 nonfree。库以动态链接方式使用。源码、许可与构建选项随仓库提供。
- [libvpx v1.13.0](https://github.com/webmproject/libvpx/tree/v1.13.0) 的上游标签源码为 `libvpx-1.13.0.tar.gz`。包含 LICENSE、PATENTS 和 AUTHORS。

各源码包的固定摘要、完整编译参数以及对构建工具的兼容处理见 [构建脚本](../scripts/build-arm64-decoder.sh)。
