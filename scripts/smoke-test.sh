#!/usr/bin/env bash
# Unpacks the portable archives in dist/release and runs them with no Java on PATH.
# Works on Linux, macOS and Windows (Git Bash). On Linux without a display, run it under xvfb-run.
set -euo pipefail

cd "$(dirname "$0")/.."
version=$(awk -F'[<>]' '/<version>/ { print $3; exit }' pom.xml)
release="$PWD/dist/release"
work=$(mktemp -d)
desktop_pid=""

case "$(uname -s)" in
    Linux) os=linux ;;
    Darwin) os=macos ;;
    *) os=windows ;;
esac
python=$(command -v python3 || command -v python)

stop_desktop() {
    [ -n "$desktop_pid" ] || return 0
    if [ "$os" = windows ]; then
        taskkill //F //T //PID "$(cat "/proc/$desktop_pid/winpid")" >/dev/null 2>&1 || true
    else
        pkill -P "$desktop_pid" 2>/dev/null || true
        kill "$desktop_pid" 2>/dev/null || true
    fi
    wait "$desktop_pid" 2>/dev/null || true
    desktop_pid=""
}
trap 'stop_desktop; rm -rf "$work" 2>/dev/null || true' EXIT

fail() { echo "SMOKE TEST FAILED: $1" >&2; exit 1; }

# Runs a packaged launcher without JAVA_HOME and without any Java on PATH.
no_java() {
    if [ "$os" = windows ]; then
        env -u JAVA_HOME -u JAVA_TOOL_OPTIONS PATH="/c/Windows/System32:/c/Windows" "$@"
    else
        env -i HOME="$HOME" PATH=/nonexistent DISPLAY="${DISPLAY:-}" XAUTHORITY="${XAUTHORITY:-}" "$@"
    fi
}

extract() {
    local found
    found=$(find "$release" -maxdepth 1 \( -name "unbox-$1-$version-$os-*.tar.gz" -o -name "unbox-$1-$version-$os-*.zip" \))
    [ -n "$found" ] || fail "no $1 archive in dist/release"
    mkdir "$work/$1"
    case "$found" in
        *.zip) "$python" -I -m zipfile -e "$found" "$work/$1" ;; # Git Bash may lack unzip
        *) tar -xzf "$found" -C "$work/$1" ;;
    esac
}

extract cli
extract desktop
cli_top=$(echo "$work/cli"/unbox-cli-*)
desktop_top=$(echo "$work/desktop"/unbox-desktop-*)
case "$os" in
    linux) cli="$cli_top/bin/unbox"; desktop="$desktop_top/bin/Unbox" ;;
    macos) cli="$cli_top/unbox.app/Contents/MacOS/unbox"; desktop="$desktop_top/Unbox.app/Contents/MacOS/Unbox" ;;
    windows) cli="$cli_top/unbox/unbox.exe"; desktop="$desktop_top/Unbox/Unbox.exe" ;;
esac

got=$(no_java "$cli" --version | tr -d '\r')
[ "$got" = "Unbox CLI $version" ] || fail "--version printed '$got', expected 'Unbox CLI $version'"

# Relative paths keep Git Bash from having to translate them for the Windows programs.
mkdir -p "$work/data/input/sub"
(
    cd "$work/data"
    printf 'hello from unbox\n%.0s' $(seq 1 500) > input/a.txt
    printf 'nested file\n' > input/sub/b.txt
    "$python" -I -m zipfile -c test.zip input
    no_java "$cli" unpack --keep-archive -o out test.zip
    diff -r input out/input || fail "extracted files differ from the originals"
    [ -f test.zip ] || fail "--keep-archive removed the archive"
)
echo "CLI OK"

no_java "$desktop" > "$work/desktop.log" 2>&1 &
desktop_pid=$!
sleep 20
alive=1
kill -0 "$desktop_pid" 2>/dev/null || alive=0
stop_desktop
cat "$work/desktop.log"
[ "$alive" = 1 ] || fail "the desktop app exited during startup"
if grep -qE 'Exception|Error:' "$work/desktop.log"; then
    fail "the desktop app logged an error during startup"
fi
echo "Desktop OK"
