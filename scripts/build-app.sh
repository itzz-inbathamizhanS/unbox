#!/usr/bin/env bash
# Builds self-contained Unbox packages for macOS or Linux (they bundle their own Java runtime).
# Requires a JDK 21+ with jpackage. Output: dist/cli, dist/desktop and dist/release.
#
# Usage: scripts/build-app.sh [--skip-build] [--no-installer]
set -euo pipefail

skip_build=0
installer=1
for arg in "$@"; do
    case "$arg" in
        --skip-build) skip_build=1 ;;
        --no-installer) installer=0 ;;
        *) echo "Unknown option: $arg" >&2; exit 2 ;;
    esac
done

cd "$(dirname "$0")/.."

case "$(uname -s)" in
    Linux) os=linux ;;
    Darwin) os=macos ;;
    *) echo "Unsupported system. On Windows use scripts/build-exe.ps1." >&2; exit 2 ;;
esac
case "$(uname -m)" in
    x86_64 | amd64) arch=x64 ;;
    arm64 | aarch64) arch=arm64 ;;
    *) echo "Unsupported architecture: $(uname -m)" >&2; exit 2 ;;
esac

jpackage="${JAVA_HOME:+$JAVA_HOME/bin/}jpackage"
command -v "$jpackage" >/dev/null || { echo "jpackage not found. Install JDK 21+ and set JAVA_HOME." >&2; exit 1; }

# The first <version> in the parent pom is the project version.
version=$(awk -F'[<>]' '/<version>/ { print $3; exit }' pom.xml)
[ -n "$version" ] || { echo "Could not read the version from pom.xml" >&2; exit 1; }
app_version=${version%%-*}
# macOS refuses a bundle version starting with 0. Only the bundle metadata differs; file names keep $version.
if [ "$os" = macos ] && [ "${app_version%%.*}" = 0 ]; then
    app_version=1.0.0
fi

if [ "$skip_build" = 0 ]; then
    bash ./mvnw -B -q -DskipTests package
fi

rm -rf dist/cli dist/desktop dist/release target/jpackage
mkdir -p dist/cli dist/desktop dist/release target/jpackage/cli target/jpackage/desktop
release="$PWD/dist/release"

cp unbox-cli/target/unbox-cli.jar LICENSE THIRD-PARTY-NOTICES.txt target/jpackage/cli/
cp unbox-desktop/target/unbox-desktop.jar LICENSE THIRD-PARTY-NOTICES.txt target/jpackage/desktop/

icon=()
if [ "$os" = macos ]; then icon_file=unbox-desktop/src/main/packaging/unbox.icns
else icon_file=unbox-desktop/src/main/packaging/unbox.png; fi
if [ -f "$icon_file" ]; then icon=(--icon "$icon_file"); fi

# image <kind> <launcher name> <main jar>
image() {
    local mac=()
    if [ "$os" = macos ]; then mac=(--mac-package-identifier "dev.unbox.$1"); fi
    "$jpackage" --type app-image --name "$2" --app-version "$app_version" --vendor Unbox \
        --input "target/jpackage/$1" --main-jar "$3" --dest "dist/$1" \
        ${mac[@]+"${mac[@]}"} ${icon[@]+"${icon[@]}"}
}

# archive <kind> <jpackage output directory name>
archive() {
    local name="unbox-$1-$version-$os-$arch"
    local top="target/jpackage/archive/$name"
    mkdir -p "$top"
    if [ "$os" = macos ]; then
        cp -R "dist/$1/$2" "$top/"
    else
        cp -R "dist/$1/$2/." "$top/"
    fi
    cp LICENSE THIRD-PARTY-NOTICES.txt "$top/"
    COPYFILE_DISABLE=1 tar -czf "$release/$name.tar.gz" -C target/jpackage/archive "$name"
}

image cli unbox unbox-cli.jar
image desktop Unbox unbox-desktop.jar
if [ "$os" = macos ]; then
    archive cli unbox.app
    archive desktop Unbox.app
else
    archive cli unbox
    archive desktop Unbox
fi

if [ "$installer" = 1 ] && [ "$os" = macos ]; then
    dmg() {
        "$jpackage" --type dmg --app-image dist/desktop/Unbox.app --name Unbox \
            --app-version "$app_version" --dest target/jpackage/dmg
    }
    # hdiutil occasionally reports "resource busy" on hosted machines, so try twice.
    dmg || { rm -rf target/jpackage/dmg; sleep 10; dmg; }
    mv target/jpackage/dmg/*.dmg "$release/unbox-desktop-$version-$os-$arch.dmg"
elif [ "$installer" = 1 ]; then
    if command -v dpkg-deb >/dev/null && command -v fakeroot >/dev/null; then
        "$jpackage" --type deb --app-image dist/desktop/Unbox --name Unbox \
            --app-version "$app_version" --vendor Unbox --license-file LICENSE \
            --linux-package-name unbox-desktop --linux-shortcut --linux-menu-group Utility \
            --dest target/jpackage/deb ${icon[@]+"${icon[@]}"}
        mv target/jpackage/deb/*.deb "$release/unbox-desktop-$version-$os-$arch.deb"
    else
        echo "Skipping the .deb: dpkg-deb and fakeroot are needed." >&2
    fi
fi

echo "Packages in dist/release:"
ls -l "$release"
