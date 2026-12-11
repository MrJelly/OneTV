"""Check actual release ZIP contents, including the universal APK."""
import pathlib
import re
import sys
import zipfile

allowed = {'armeabi-v7a', 'arm64-v8a'}
paths = [pathlib.Path(value) for value in sys.argv[1:]]
if not paths:
    raise SystemExit('Pass release APK paths')
for path in paths:
    with zipfile.ZipFile(path) as archive:
        native = {name for name in archive.namelist() if name.startswith('lib/') and name.endswith('.so')}
        abis = {name.split('/')[1] for name in native}
        if ('kitkat' in path.name or path.parent.parts[-5:] == ('kitkat', 'app', 'outputs', 'apk', 'release')) and native != {'lib/armeabi-v7a/libconscrypt_jni.so'}:
            raise SystemExit(f'Unexpected Android 4.4 native libraries in {path.name}: {sorted(native)}')
        if '-modern-armeabi-v7a.apk' in path.name:
            required = {'libavcodec.so', 'libavutil.so', 'libmedia3ext.so', 'libswresample.so', 'libswscale.so'}
            if abis != {'armeabi-v7a'} or {pathlib.PurePosixPath(lib).name for lib in native} != required:
                raise SystemExit(f'Unexpected modern ARMv7 native libraries in {path.name}: {sorted(native)}')
        if any(name.endswith('.apk') for name in archive.namelist()):
            raise SystemExit(f'Unexpected nested APK in {path.name}')
    if not abis or not abis <= allowed:
        raise SystemExit(f'Unexpected native architectures in {path.name}: {sorted(abis)}')
    if ('universal' in path.name or re.match(r'One-[0-9.]+\.apk$', path.name)) and abis != allowed:
        raise SystemExit(f'Missing ARM architecture in {path.name}: {sorted(abis)}')
    print(f'{path.name}: {path.stat().st_size:,} bytes; {", ".join(sorted(abis))}')
