#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
  echo "Usage: $0 <jpackage-app-image-dir> <output.AppImage> <appimagetool-cache>" >&2
  exit 2
fi

source_image=$(realpath "$1")
output=$(realpath -m "$2")
tool_cache=$(realpath -m "$3")
[[ -d "$source_image" ]] || { echo "App image directory not found: $source_image" >&2; exit 2; }
[[ "$output" == *.AppImage ]] || { echo "Output must end in .AppImage: $output" >&2; exit 2; }

machine=${APPIMAGE_ARCH:-$(uname -m)}
case "$machine" in
  x86_64|amd64) appimage_arch=x86_64 ;;
  aarch64|arm64) appimage_arch=aarch64 ;;
  *) echo "Unsupported AppImage architecture: $machine" >&2; exit 2 ;;
esac
[[ "$output" == *-"$appimage_arch".AppImage ]] || {
  echo "Output filename must end in -$appimage_arch.AppImage: $output" >&2
  exit 2
}
launcher="$source_image/bin/MicMask"
[[ -x "$launcher" ]] || { echo "MicMask launcher not found in app image: $launcher" >&2; exit 2; }
launcher_description=$(LC_ALL=C file -b "$launcher")
case "$appimage_arch" in
  x86_64) [[ "$launcher_description" == *"x86-64"* ]] || { echo "Expected x86_64 app launcher, got: $launcher_description" >&2; exit 2; } ;;
  aarch64) [[ "$launcher_description" == *"aarch64"* ]] || { echo "Expected AArch64 app launcher, got: $launcher_description" >&2; exit 2; } ;;
esac
mkdir -p "$(dirname "$output")" "$(dirname "$tool_cache")"

if [[ -n "${APPIMAGETOOL:-}" ]]; then
  if [[ "$APPIMAGETOOL" == */* ]]; then
    appimagetool=$(realpath "$APPIMAGETOOL")
  else
    appimagetool=$(command -v "$APPIMAGETOOL" || true)
  fi
  [[ -n "$appimagetool" && -x "$appimagetool" ]] || { echo "APPIMAGETOOL is not executable: $APPIMAGETOOL" >&2; exit 2; }
else
  appimagetool=$tool_cache
  if [[ ! -x "$appimagetool" ]]; then
    echo "Downloading the official $appimage_arch appimagetool and verifying its GitHub SHA-256 digest..."
    python3 - "$appimagetool" "$appimage_arch" <<'PY'
import hashlib
import json
import os
import pathlib
import sys
import time
import urllib.error
import urllib.request

out = pathlib.Path(sys.argv[1])
arch = sys.argv[2]
asset_name = f"appimagetool-{arch}.AppImage"
api = "https://api.github.com/repos/AppImage/appimagetool/releases/tags/continuous"
headers = {"User-Agent": "MicMask-Linux-AppImage-Packaging"}
req = urllib.request.Request(api, headers=headers)
for attempt in range(1, 4):
    try:
        response = urllib.request.urlopen(req, timeout=30)
        break
    except (urllib.error.URLError, OSError) as error:
        if attempt == 3:
            raise
        print(f"GitHub release metadata request failed ({error}); retry {attempt + 1}/3", file=sys.stderr, flush=True)
        time.sleep(attempt)
with response:
    release = json.load(response)
asset = next((a for a in release.get("assets", []) if a.get("name") == asset_name), None)
if asset is None:
    raise SystemExit(f"Official appimagetool asset is missing: {asset_name}")
digest = asset.get("digest", "")
if not digest.startswith("sha256:"):
    raise SystemExit("GitHub release did not provide a SHA-256 digest; refusing an unchecked appimagetool download")
expected = digest.removeprefix("sha256:")
tmp = out.with_name(out.name + ".download")
request = urllib.request.Request(asset["browser_download_url"], headers=headers)
for attempt in range(1, 4):
    hasher = hashlib.sha256()
    tmp.unlink(missing_ok=True)
    try:
        with urllib.request.urlopen(request, timeout=90) as response, tmp.open("wb") as target:
            while True:
                chunk = response.read(1024 * 1024)
                if not chunk:
                    break
                hasher.update(chunk)
                target.write(chunk)
        break
    except (urllib.error.URLError, OSError) as error:
        if attempt == 3:
            raise
        print(f"appimagetool download failed ({error}); retry {attempt + 1}/3", file=sys.stderr, flush=True)
        time.sleep(attempt)
actual = hasher.hexdigest()
if actual != expected:
    tmp.unlink(missing_ok=True)
    raise SystemExit(f"appimagetool SHA-256 mismatch (expected {expected}, got {actual})")
os.replace(tmp, out)
out.chmod(0o755)
print(f"Verified AppImage/appimagetool {asset_name}, release commit {release.get('target_commitish')}, SHA-256 {actual}")
PY
  fi
fi

work_dir=$(mktemp -d "${TMPDIR:-/tmp}/micmask-appimage.XXXXXX")
tmp_output="${output%.AppImage}.tmp.$$.AppImage"
cleanup() {
  rm -rf "$work_dir"
  rm -f "$tmp_output"
}
trap cleanup EXIT
appdir="$work_dir/MicMask.AppDir"
mkdir -p "$appdir/usr/lib"
cp -a "$source_image" "$appdir/usr/lib/micmask"
install -m 0644 "$appdir/usr/lib/micmask/lib/MicMask.png" "$appdir/micmask.png"
cat > "$appdir/AppRun" <<'APPRUN'
#!/bin/sh
set -eu
HERE=$(dirname "$(readlink -f "$0")")
APPDIR=${APPDIR:-$HERE}
export APPDIR
exec "$APPDIR/usr/lib/micmask/bin/MicMask" "$@"
APPRUN
chmod 0755 "$appdir/AppRun"
cat > "$appdir/micmask.desktop" <<'DESKTOP'
[Desktop Entry]
Name=MicMask
Comment=MicMask desktop audio companion for the MicMask phone app
Exec=AppRun
Icon=micmask
Terminal=false
Type=Application
Categories=AudioVideo;Utility;
DESKTOP
if command -v desktop-file-validate >/dev/null 2>&1; then
  desktop-file-validate "$appdir/micmask.desktop"
fi

echo "Creating single-file $appimage_arch AppImage: $output"
ARCH="$appimage_arch" APPIMAGE_EXTRACT_AND_RUN=1 "$appimagetool" "$appdir" "$tmp_output"
[[ -s "$tmp_output" ]] || { echo "appimagetool did not produce an output file" >&2; exit 1; }
python3 - "$tmp_output" <<'PY'
import pathlib, sys
p = pathlib.Path(sys.argv[1])
with p.open("rb") as f:
    if f.read(4) != b"\x7fELF":
        raise SystemExit("Generated AppImage does not start with an ELF runtime")
PY
chmod 0755 "$tmp_output"
mv -f "$tmp_output" "$output"
echo "AppImage ready: $output ($(du -h "$output" | cut -f1))"
