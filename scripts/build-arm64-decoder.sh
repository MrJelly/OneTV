#!/usr/bin/env bash
# Rebuild the ARM64 part of the pinned NextLib media3ext decoder. Run from the repository root.
set -euo pipefail
export LC_ALL=C SOURCE_DATE_EPOCH=1723172400
ROOT="$(pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME}/ndk/28.2.13676358}"
PY="${PYTHON:-python3}"
case "$(uname -s)" in
    MINGW*|MSYS*) HOST=windows-x86_64; NDK="$(cygpath -u "$NDK")"; SHELL_ARG="$(cygpath -m /usr/bin/bash.exe)"
        if [[ "$PY" == *:* ]]; then PY="$(cygpath -u "$PY")"; fi ;;
    Linux*) HOST=linux-x86_64; SHELL_ARG=/bin/bash ;;
    Darwin*) HOST=darwin-x86_64; SHELL_ARG=/bin/bash ;;
    *) echo "Use Linux, macOS or Git Bash with the Android NDK" >&2; exit 1 ;;
esac
export PATH="$NDK/toolchains/llvm/prebuilt/$HOST/bin:$NDK/prebuilt/$HOST/bin:$PATH"
grep -q 'Pkg.Revision = 28.2.13676358' "$NDK/source.properties"
mkdir -p build
WORK="$(mktemp -d "$ROOT/build/decoder.XXXXXXXX")"
echo "Building in $WORK"
export TMPDIR="$WORK/tmp"
mkdir -p "$TMPDIR" "$WORK/external/lib" "$WORK/external/include/vpx" "$WORK/out"
export CC="clang --target=aarch64-linux-android21" CXX="clang++ --target=aarch64-linux-android21"
export AR=llvm-ar LD="$CC" AS="$CC -c" NM=llvm-nm RANLIB=llvm-ranlib STRIP=llvm-strip
export SHELL=/usr/bin/bash CONFIG_SHELL=/usr/bin/bash
JOBS="${JOBS:-4}"
build() { make SHELL="$SHELL_ARG" -j"$JOBS" "$@"; }

# The archive hashes pin the source as well as the Java/native interface.
(
  cd native
  "$PY" - <<'PY'
from pathlib import Path
from hashlib import sha256
sources = {
    "nextlib-source.tar.gz":"c075365b07884129cebf4699f76d5b633484be99bbae82c2a86c089094dda39d",
    "ffmpeg-6.0.tar.gz":"f4ccf961403752c93961927715f524576d1f4dd02cd76d8c76aed3bbe6686656",
    "libvpx-1.13.0.tar.gz":"cb2a393c9c1fae7aba76b950bb0ad393ba105409fe1a147ccd61b0aaa1501066"
}
for archive, digest in sources.items():
    if sha256(Path(archive).read_bytes()).hexdigest()!=digest:
        raise SystemExit("Unexpected archive: "+archive)
PY
)
cd "$WORK"
for src in nextlib-source ffmpeg-6.0 libvpx-1.13.0; do tar -xzf "$ROOT/native/$src.tar.gz"; done

cd libvpx-1.13.0
bash ./configure --enable-vp8 --enable-vp9 --enable-static --disable-shared --disable-examples --disable-docs \
  --enable-realtime-only --enable-install-libs --enable-multithread --disable-webm-io --disable-libyuv \
  --enable-better-hw-compatibility --disable-runtime-cpu-detect --disable-unit-tests --enable-pic --force-target=armv8-android-gcc
build target=libs SRC_PATH=. SRC_PATH_BARE=. libvpx.a
cp libvpx.a ../external/lib/
cp vpx/*.h ../external/include/vpx/

cd ../ffmpeg-6.0
decoders=vorbis,opus,flac,alac,pcm_mulaw,pcm_alaw,mp3,amrnb,amrwb,aac,ac3,eac3,dca,mlp,truehd,h264,hevc,mpeg2video,mpegvideo,libvpx_vp8,libvpx_vp9
bash ./configure --enable-cross-compile --arch=aarch64 --cpu=armv8-a \
  --cc="$CC" --cxx="$CXX" --as="$CC" --ld="$CC" --nm=llvm-nm --ar=llvm-ar --ranlib=llvm-ranlib --strip=llvm-strip --pkg-config=false \
  --extra-cflags="-O3 -fPIC -I../external/include -Wno-error=incompatible-function-pointer-types" \
  --extra-ldflags="-L../external/lib -Wl,-z,max-page-size=16384" --target-os=android --enable-shared --disable-static \
  --disable-doc --disable-programs --disable-everything --disable-autodetect --disable-vulkan --disable-avdevice \
  --disable-avformat --disable-network --disable-postproc --disable-avfilter --disable-symver --enable-parsers \
  --enable-swresample --enable-swscale --enable-libvpx --enable-version3 --extra-ldexeflags=-pie --disable-debug --enable-decoder="$decoders"
# Windows build shells truncate long link commands. GNU make writes the object list to a response file.
if [[ "$HOST" == windows-* ]]; then
    "$PY" - <<'PY'
from pathlib import Path
p = Path("ffbuild/library.mak")
old = "$$(filter %.o,$$^) $(FFEXTRALIBS)"
text = p.read_text()
if text.count(old)!=1: raise SystemExit("Unexpected FFmpeg makefile")
p.write_bytes(text.replace(old,"$$(file >$$@.rsp,$$(filter %.o,$$^))@$$@.rsp $(FFEXTRALIBS)").encode())
PY
fi
build
for name in avutil swscale avcodec swresample; do
  llvm-strip --strip-unneeded -o "../out/lib$name.so" "lib$name/lib$name.so"
done
clang++ --target=aarch64-linux-android21 -O2 -fPIC -std=c++17 -static-libstdc++ -shared -Wl,-z,max-page-size=16384 -Wl,--no-undefined -Wl,-soname,libmedia3ext.so \
    -idirafter . ../nextlib-*/media3ext/src/main/cpp/*.cpp -L../out -lavutil -lavcodec -lswresample -lswscale -llog -landroid -o ../out/libmedia3ext.so
llvm-strip --strip-unneeded ../out/libmedia3ext.so

cd "$WORK/out"
"$PY" - <<'PY'
from pathlib import Path
import zipfile
with zipfile.ZipFile("../nextlib-arm64-v8a.zip","w",zipfile.ZIP_DEFLATED) as archive:
    for file in sorted(Path.cwd().glob("*.so")):
        info = zipfile.ZipInfo("jni/arm64-v8a/"+file.name)
        info.external_attr = 0o100644 << 16
        archive.writestr(info,file.read_bytes(),compress_type=zipfile.ZIP_DEFLATED,compresslevel=9)
PY
echo "Generated $WORK/nextlib-arm64-v8a.zip"
