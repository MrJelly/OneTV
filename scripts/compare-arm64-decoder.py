import pathlib
import sys
import zipfile


required = {f'lib/arm64-v8a/lib{name}.so' for name in ('avcodec', 'avutil', 'swscale', 'swresample', 'media3ext')}
if len(sys.argv[1:]) != 2:
    raise SystemExit('Provide baseline and trial APKs')
sizes = []
for name in sys.argv[1:]:
    apk = pathlib.Path(name)
    with zipfile.ZipFile(apk) as archive:
        native = {entry.filename: entry.compress_size for entry in archive.infolist()
                  if entry.filename.startswith('lib/') and entry.filename.endswith('.so')}
    if set(native) != required:
        raise SystemExit(f'{apk.name}: unexpected libraries: {sorted(native)}')
    size = apk.stat().st_size
    sizes.append(size)
    print(f'{apk.name}: {size:,} APK bytes; {sum(native.values()):,} compressed native bytes')

print(f'APK reduction: {sizes[0] - sizes[1]:,} bytes')
