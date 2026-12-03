"""Prepare a disposable Nextlib v0.8.2 checkout for the ARM64 decoder trial."""
import pathlib
import re
import subprocess
import sys


root = pathlib.Path(sys.argv[1]).resolve()
revision = subprocess.check_output(['git', '-C', str(root), 'rev-parse', 'HEAD'], text=True).strip()
if revision != '50eedfd724336ad7c8cd78c2791080c8307f0760':
    raise SystemExit(f'Unexpected Nextlib revision: {revision}')

setup = root / 'ffmpeg/setup.sh'
gradle = root / 'media3ext/build.gradle.kts'
if subprocess.check_output(['git', '-C', str(root), 'status', '--porcelain'], text=True).strip():
    raise SystemExit('Use a clean, disposable Nextlib checkout')


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise SystemExit(f'Expected exactly one occurrence of {old!r}')
    return text.replace(old, new)


setup_text = replace_once(setup.read_text(encoding='utf-8'),
                          'ANDROID_ABIS="x86 x86_64 armeabi-v7a arm64-v8a"',
                          'ANDROID_ABIS="arm64-v8a"')
# Media3 supplies packets and handles transport. The JNI bridge still needs swscale and swresample.
flags = ('--enable-parsers', '--enable-demuxers', '--enable-avformat', '--enable-mbedtls',
         '--enable-protocol=file,http,https,mmsh,mmst,pipe,rtmp,rtmps,rtmpt,rtmpts,rtp,tls')
for flag in flags:
    setup_text, count = re.subn(r'(?m)^[ \t]*' + re.escape(flag) + r' \\\n', '', setup_text)
    if count != 1:
        raise SystemExit(f'Could not isolate {flag}')
setup_text = replace_once(setup_text, '  buildMbedTLS\n', '')
setup_text = replace_once(setup_text, "  # Download MbedTLS source code if it doesn't exist\n"
                          '  if [[ ! -d "$MBEDTLS_DIR" ]]; then\n'
                          '    downloadMbedTLS\n'
                          '  fi\n\n', '')
setup_text = replace_once(setup_text, '      --disable-debug \\\n', '      --disable-debug --disable-network \\\n')
gradle_text = replace_once(gradle.read_text(encoding='utf-8'),
                           'abiFilters += listOf("x86", "x86_64", "armeabi-v7a", "arm64-v8a")',
                           'abiFilters += listOf("arm64-v8a")')
setup.write_text(setup_text, encoding='utf-8', newline='\n')
gradle.write_text(gradle_text, encoding='utf-8', newline='\n')
