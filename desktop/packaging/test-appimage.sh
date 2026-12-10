#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 3 ]]; then
  echo "Usage: $0 <MicMask-<version>-<arch>.AppImage> [expected-version] [expected-arch]" >&2
  exit 2
fi

app=$(realpath "$1")
expected_version=${2:-}
machine=${3:-$(uname -m)}
case "$machine" in
  x86_64|amd64) expected_arch=x86_64 ;;
  aarch64|arm64) expected_arch=aarch64 ;;
  *) echo "Unsupported expected AppImage architecture: $machine" >&2; exit 2 ;;
esac
[[ -f "$app" && -x "$app" ]] || { echo "AppImage is missing or not executable: $app" >&2; exit 1; }
elf_magic=$(od -An -N4 -tx1 "$app" | tr -d ' \n')
[[ "$elf_magic" == "7f454c46" ]] || { echo "AppImage does not start with an ELF runtime" >&2; exit 1; }
file_description=$(LC_ALL=C file -b "$app")
case "$expected_arch" in
  x86_64) [[ "$file_description" == *"x86-64"* ]] || { echo "Expected x86_64 AppImage, got: $file_description" >&2; exit 1; } ;;
  aarch64) [[ "$file_description" == *"aarch64"* ]] || { echo "Expected AArch64 AppImage, got: $file_description" >&2; exit 1; } ;;
esac

if [[ -n "$expected_version" ]]; then
  [[ "$(basename "$app")" == "MicMask-$expected_version-$expected_arch.AppImage" ]] || {
    echo "AppImage filename does not match expected version '$expected_version' and architecture '$expected_arch'" >&2
    exit 1
  }
fi

tmp=$(mktemp -d "${TMPDIR:-/tmp}/micmask-appimage-test.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
(
  cd "$tmp"
  timeout 120s "$app" --appimage-extract >extract.log 2>&1 || { cat extract.log >&2; exit 1; }
)
root="$tmp/squashfs-root"
for rel in AppRun micmask.desktop micmask.png usr/lib/micmask/bin/MicMask usr/lib/micmask/lib/runtime/lib/modules; do
  [[ -s "$root/$rel" ]] || { echo "Missing AppImage component: $rel" >&2; exit 1; }
done
[[ -x "$root/AppRun" ]] || { echo "AppRun is not executable" >&2; exit 1; }
[[ -x "$root/usr/lib/micmask/bin/MicMask" ]] || { echo "MicMask launcher is not executable" >&2; exit 1; }
launcher_description=$(LC_ALL=C file -b "$root/usr/lib/micmask/bin/MicMask")
case "$expected_arch" in
  x86_64) [[ "$launcher_description" == *"x86-64"* ]] || { echo "Expected x86_64 MicMask launcher, got: $launcher_description" >&2; exit 1; } ;;
  aarch64) [[ "$launcher_description" == *"aarch64"* ]] || { echo "Expected AArch64 MicMask launcher, got: $launcher_description" >&2; exit 1; } ;;
esac
grep -Fxq 'Name=MicMask' "$root/micmask.desktop"
grep -Fxq 'Exec=AppRun' "$root/micmask.desktop"
grep -Fxq 'Icon=micmask' "$root/micmask.desktop"

if [[ -n "$expected_version" ]]; then
  version_out="$tmp/version-out.txt"
  mkdir -p "$tmp/home" "$tmp/data"
  (cd "$tmp" && HOME="$tmp/home" XDG_DATA_HOME="$tmp/data" "$root/AppRun" "--version-out=$version_out") >"$tmp/version-probe.log" 2>&1 || {
    cat "$tmp/version-probe.log" >&2
    echo "AppImage version probe failed" >&2
    exit 1
  }
  [[ -s "$version_out" ]] || { cat "$tmp/version-probe.log" >&2; echo "AppImage did not write --version-out" >&2; exit 1; }
  actual_version=$(<"$version_out")
  [[ "$actual_version" == "$expected_version" ]] || {
    echo "Version mismatch: expected '$expected_version', launcher reported '$actual_version'" >&2
    exit 1
  }
  printf 'Verified build version: %s (filename, architecture, and --version-out match).\n' "$actual_version"
fi

printf 'AppImage layout OK: %s\n' "$file_description"
printf 'Verified AppRun, .desktop metadata, icon, matching MicMask launcher, and bundled Java runtime.\n'
