"""Prepare release notes and deterministic plugin metadata without modifying GitHub."""
import argparse
import hashlib
import json
import re
from pathlib import Path


VERSION = re.compile(r"[0-9]+\.[0-9]+(?:\.[0-9]+)?")


def main_notes(changelog, version, mode):
    if not VERSION.fullmatch(version):
        raise ValueError("Invalid APK version")
    if mode in ("draft", "published", "verify"):
        return None  # Existing release text belongs to its author.
    if mode != "new":
        raise ValueError("Unknown release state")
    lines = changelog.read_text(encoding="utf-8-sig").splitlines()
    headings = [i for i, line in enumerate(lines) if line.strip() == "## " + version]
    if len(headings) != 1:
        raise ValueError(f"Expected one '## {version}' in {changelog}")
    start = headings[0] + 1
    end = next((i for i in range(start, len(lines)) if re.match(r"^#{1,2}\s", lines[i])), len(lines))
    notes = "\n".join(lines[start:end]).strip()
    if not re.sub(r"<!--.*?-->", "", notes, flags=re.S).strip():
        raise ValueError(f"Empty release notes for {version}")
    return notes + "\n"


def plugin_header(directory, version, code, min_sdk):
    if not VERSION.fullmatch(version) or code <= 0 or min_sdk <= 0:
        raise ValueError("Invalid plugin version")
    assets = {}
    for abi in ("armeabi-v7a", "arm64-v8a"):
        name = f"One-gecko-plugin-{version}-{abi}.apk"
        path = directory / name
        if not path.is_file() or not path.stat().st_size:
            raise ValueError(f"Missing plugin APK: {name}")
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        assets[abi] = {"name": name, "sha256": digest}
    if set(directory.glob("*.apk")) != {directory / asset["name"] for asset in assets.values()}:
        raise ValueError("Only one plugin package per architecture is allowed")
    manifest = {"version": version, "code": code, "minSdk": min_sdk, "assets": assets}
    # Keep the original comment readable by clients predating the manifest.
    return f"<!-- versionCode={code} -->\n<!-- onetv-plugin {json.dumps(manifest, separators=(',', ':'))} -->"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    notes = commands.add_parser("notes")
    notes.add_argument("version")
    notes.add_argument("mode", choices=("new", "draft", "published", "verify"))
    plugin = commands.add_parser("plugin")
    plugin.add_argument("version")
    plugin.add_argument("code", type=int)
    plugin.add_argument("min_sdk", type=int)
    args = parser.parse_args()
    try:
        if args.command == "plugin":
            print(plugin_header(Path("dist"), args.version, args.code, args.min_sdk))
        else:
            text = main_notes(Path("CHANGELOG.md"), args.version, args.mode)
            if text is not None:
                Path("release-notes.md").write_text(text, encoding="utf-8")
    except (OSError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
