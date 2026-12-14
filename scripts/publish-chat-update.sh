#!/usr/bin/env bash
# Builds the debug chat APK (app.cmuxpocket.chat, signed with ~/.android/debug.keystore)
# and publishes it to the gateway's updates_dir for the in-app updater.
# Usage: scripts/publish-chat-update.sh [--dir UPDATES_DIR] [--notes TEXT]
set -euo pipefail

dir="$HOME/Library/Application Support/cmux-pocket-chat/updates"
notes=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dir) dir="$2"; shift 2 ;;
    --notes) notes="$2"; shift 2 ;;
    *) echo "usage: $0 [--dir UPDATES_DIR] [--notes TEXT]" >&2; exit 2 ;;
  esac
done

root="$(cd "$(dirname "$0")/.." && pwd)"
# Minutes since 2020-01-01 UTC: monotonic per minute, stays < 2^31 for ~4000 years.
version_code=$(( ($(date -u +%s) - 1577836800) / 60 ))
version_name="0.4.2-chat.$(git -C "$root" rev-parse --short HEAD)"

# clean: Kotlin inlines BuildConfig.VERSION_CODE / VERSION_NAME, and an incremental build after a plain
# test build (versionCode 10) kept the stale 10, so the installed app kept offering itself as an update.
(cd "$root/android" && ./gradlew clean assembleDebug --no-daemon -q \
  -PacceptanceVersionCode="$version_code" -PversionNameOverride="$version_name")

apk="$root/android/app/build/outputs/apk/debug/app-debug.apk"
file="cmux-pocket-chat-$version_code.apk"
mkdir -p "$dir"
cp "$apk" "$dir/$file.tmp" && mv "$dir/$file.tmp" "$dir/$file"
sha=$(shasum -a 256 "$dir/$file" | cut -d' ' -f1)
size=$(stat -f %z "$dir/$file")

# latest.json is written last and atomically so a phone never sees a half-copied APK.
python3 - "$dir/latest.json" "$version_code" "$version_name" "$sha" "$size" "$notes" "$file" <<'EOF'
import json, os, sys
out, code, name, sha, size, notes, file = sys.argv[1:]
tmp = out + ".tmp"
with open(tmp, "w") as f:
    json.dump({"versionCode": int(code), "versionName": name, "sha256": sha,
               "size": int(size), "notes": notes, "file": file}, f, ensure_ascii=False)
os.replace(tmp, out)
EOF
echo "published $version_name (versionCode $version_code) -> $dir/$file"
