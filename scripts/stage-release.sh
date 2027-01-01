#!/usr/bin/env bash
# Read-only preflight. A missing release needs notes, a network error must stop the build.
set -euo pipefail
mode=verify
if [[ "$VERIFY_ONLY" != true ]]; then
    if mode="$(gh release view "$GITHUB_REF_NAME" --json isDraft,assets --jq 'if .isDraft then (if (.assets|length)>0 then "staged" else "draft" end) else "published" end' 2> "$RUNNER_TEMP/release-error")"; then
        if [[ "$mode" == published ]]; then echo 'published=true' >> "$GITHUB_OUTPUT"; fi
        if [[ "$mode" == staged ]]; then
            mode=draft
            mkdir staged
            gh release download "$GITHUB_REF_NAME" --dir staged
            ready=true
            for suffix in '' -arm64-v8a -armeabi-v7a -kitkat-armeabi-v7a -modern-armeabi-v7a; do
                if [[ ! -s "staged/One-$APK_VERSION$suffix.apk" ]]; then ready=false; fi
            done
            if [[ "$ready" == true && -s staged/SHA256SUMS.txt ]]; then
                echo 'ready=true' >> "$GITHUB_OUTPUT"
            fi
        fi
    elif grep -qi 'release not found' "$RUNNER_TEMP/release-error"; then
        mode=new
    else
        cat "$RUNNER_TEMP/release-error" >&2
        exit 1
    fi
fi
python3 scripts/release_metadata.py notes "$APK_VERSION" "$mode" || exit 1
echo "mode=$mode" >> "$GITHUB_OUTPUT"
