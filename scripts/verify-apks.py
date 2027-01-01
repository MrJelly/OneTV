"""Verify the exact Android package variant, ABI and loadable ELF segments before signing or publishing."""
import argparse
import hashlib
import re
import struct
import zipfile
from pathlib import Path

V7 = "armeabi-v7a"
V8 = "arm64-v8a"
CODECS = {"libavcodec.so", "libavutil.so", "libmedia3ext.so", "libswresample.so", "libswscale.so"}
TLS = {"libconscrypt_jni.so"}
GECKO = {
    "libfreebl3.so", "libipcclientcerts.so", "liblgpllibs.so", "libmozavcodec.so", "libmozavutil.so",
    "libmozglue.so", "libnss3.so", "libnssckbi.so", "libplugin-container.so", "libsoftokn3.so", "libxul.so",
}
BASE = {"AndroidManifest.xml", "classes.dex", "assets/sniffer/page-tools.js"}
APP_FILES = {"assets/remote.html", "assets/weather-cities.dat", "assets/one-calendar-2020-2100.pak", "assets/device-adapters.json"}
PLUGIN_FILES = {"assets/omni.ja"} | {"assets/sniffer/" + f for f in ("bg.js", "content.js", "manifest.json")}
# Fingerprint of all eleven upstream ARM64 .so files, sorted by filename, from the pinned Mozilla 115.0.20230726201356 AAR.
GECKO_115_ARM64 = "bd84302eab385911f9ff0580de6628684818d80de1de76116e426a081b3c3867"


def package_layout(path):
    """Derive the expected contents only from build or release names, never the zip's own ABI list."""
    dist = re.fullmatch(r"One-(gecko-plugin-)?\d+\.\d+(?:\.\d+)?(?:-(kitkat|modern))?(?:-(armeabi-v7a|arm64-v8a))?\.apk", path.name)
    built = re.fullmatch(r"(app|gecko-plugin)-(universal|armeabi-v7a|arm64-v8a)-(?:release|debug)(?:-unsigned)?\.apk", path.name)
    if dist:
        plugin, special, abi = dist.groups()
        plugin = bool(plugin)
    elif built:
        module, abi = built.groups()
        plugin = module == "gecko-plugin"
        special = {"kitkat": "kitkat", "modern-armv7": "modern"}.get(path.parent.parts[-5] if len(path.parent.parts) >= 5 else "")
    else:
        raise ValueError(f"Unrecognized APK name: {path.name}")
    if plugin:
        if special or abi not in (V7, V8):
            raise ValueError("Expected one Gecko architecture")
        return True, {abi: GECKO}
    if special:
        if abi != V7:
            raise ValueError("Special variants are ARMv7 only")
        return False, {V7: TLS if special == "kitkat" else CODECS}
    libraries = {V7: CODECS | TLS, V8: CODECS}
    return False, libraries if not abi or abi == "universal" else {abi: libraries[abi]}


def elf_alignment(stream, size, abi, minimum):
    """Check class, endianness, machine, table bounds, every PT_LOAD and file-to-memory congruence."""
    is64 = abi == V8
    header_size, stride, machine = (64, 56, 183) if is64 else (52, 32, 40)
    header = stream.read(header_size)
    if (len(header) != header_size or header[:4] != b"\x7fELF" or header[4] != (2 if is64 else 1)
            or header[5:7] != b"\x01\x01" or struct.unpack_from("<HHI", header, 16) != (3, machine, 1)):
        raise ValueError(f"Not a little-endian {abi} shared object")
    start = struct.unpack_from("<Q" if is64 else "<I", header, 32 if is64 else 28)[0]
    ehsize, entsize, count = struct.unpack_from("<HHH", header, 52 if is64 else 40)
    if (ehsize != header_size or entsize != stride or not 1 <= count <= 1024 or
            start < header_size or start + stride * count > size):
        raise ValueError("Invalid ELF program headers")
    stream.seek(start)
    loads = []
    executable = False
    for _ in range(count):
        entry = stream.read(stride)
        if is64:
            kind, flags, offset, addr, _, filesz, memsz, align = struct.unpack("<IIQQQQQQ", entry)
        else:
            kind, offset, addr, _, filesz, memsz, flags, align = struct.unpack("<IIIIIIII", entry)
        if kind != 1:
            continue
        if offset + filesz > size or filesz > memsz:
            raise ValueError("PT_LOAD extends outside the file or its memory mapping")
        if align < minimum or align & (align - 1) or (addr - offset) % align:
            raise ValueError(f"PT_LOAD alignment {align} is incompatible with {minimum} bytes")
        executable |= bool(flags & 1 and filesz)
        loads.append(align)
    if not loads or not executable:
        raise ValueError("ELF has no executable PT_LOAD segment")
    return min(loads)


def data_offset(apk, entry):
    apk.seek(entry.header_offset)
    header = apk.read(30)
    if header[:4] != b"PK\x03\x04":
        raise ValueError("Invalid local ZIP header")
    return entry.header_offset + 30 + sum(struct.unpack_from("<HH", header, 26))


def verify(path, legacy_gecko=False):
    plugin, libraries = package_layout(path)
    if path.stat().st_size > (96 if plugin else 64) * 1024 * 1024:
        raise ValueError("APK exceeds the updater size limit")
    alignments = {}
    with zipfile.ZipFile(path) as archive, path.open("rb") as raw:
        files = set(archive.namelist())
        if len(files) != len(archive.infolist()):
            raise ValueError("Duplicate ZIP entries")
        if any(name.lower().endswith(".apk") for name in files):
            raise ValueError("Nested APK")
        required = BASE | (PLUGIN_FILES if plugin else APP_FILES)
        missing = {name for name in required if name not in files or not archive.getinfo(name).file_size}
        if missing:
            raise ValueError(f"Missing or empty files: {sorted(missing)}")
        with archive.open("classes.dex") as dex, archive.open("AndroidManifest.xml") as manifest:
            if dex.read(4) != b"dex\n" or manifest.read(4) != b"\x03\x00\x08\x00":
                raise ValueError("Invalid DEX or binary Android manifest")
        native = {name for name in files if name.startswith("lib/") and not name.endswith("/")}
        expected = {f"lib/{abi}/{lib}" for abi, libs in libraries.items() for lib in libs}
        if native != expected:
            raise ValueError(f"Missing {sorted(expected - native)}, unexpected {sorted(native - expected)}")
        for name in sorted(expected):
            entry = archive.getinfo(name)
            abi = name.split("/")[1]
            minimum = 4096 if abi == V7 or (plugin and legacy_gecko) else 16384
            if entry.compress_type == zipfile.ZIP_STORED and data_offset(raw, entry) % minimum:
                raise ValueError(f"{name} ZIP data not aligned to {minimum}")
            if entry.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError(f"Unsupported ZIP compression: {name}")
            try:
                with archive.open(entry) as lib:
                    alignments[name] = elf_alignment(lib, entry.file_size, abi, minimum)
            except ValueError as error:
                raise ValueError(f"{name}: {error}") from error
        if plugin and legacy_gecko and V8 in libraries and min(alignments.values()) < 16384:
            fingerprint = hashlib.sha256()
            for name in sorted(expected):
                with archive.open(name) as lib:
                    fingerprint.update(hashlib.file_digest(lib, "sha256").digest())
            if fingerprint.hexdigest() != GECKO_115_ARM64:
                raise ValueError("Only the original GeckoView 115 binaries may use the 4 KB compatibility profile")
        corrupt = archive.testzip()
        if corrupt is not None:
            raise ValueError(f"Corrupt ZIP entry: {corrupt}")
    return alignments


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--legacy-gecko-115", action="store_true", help="Identify the original 4 KB-only GeckoView 115 release explicitly")
    parser.add_argument("paths", type=Path, nargs="+")
    args = parser.parse_args()
    for path in args.paths:
        try:
            result = verify(path, legacy_gecko=args.legacy_gecko_115)
        except (ValueError, OSError, zipfile.BadZipFile, struct.error) as error:
            parser.error(f"{path.name}: {error}")
        arm64 = [size for name, size in result.items() if f"/{V8}/" in name]
        status = f"ARM64 minimum alignment {min(arm64)}" if arm64 else "ARMv7"
        if arm64 and min(arm64) < 16384:
            print(f"::warning::{path.name} uses the original GeckoView 115, limited to 4 KB ELF alignment.")
        print(f"{path.name}: {len(result)} libraries, {status}, {path.stat().st_size:,} bytes")


if __name__ == "__main__":
    main()
