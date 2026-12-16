#!/bin/bash
set -euo pipefail

project_dir="$(cd "$(dirname "$0")" && pwd)"
build_dir="$project_dir/.build"
configuration=debug
universal=false
dmg=false
identity=

usage() {
    printf 'Usage: %s [--release] [--universal] [--dmg] [--sign identity]\n' "$0" >&2
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --release) configuration=release ;;
        --universal) universal=true ;;
        --dmg) dmg=true; configuration=release; universal=true ;;
        --sign) shift; [[ -n "${1:-}" ]] || usage; identity="$1" ;;
        *) usage ;;
    esac
    shift
done

if [[ -z "$identity" ]]; then
    identity=-
    if [[ "$configuration" == debug && -e "$project_dir/../.git" ]]; then
        identity="$(git -C "$project_dir" config --local --get --default - komado.developmentIdentity)"
    fi
fi

args=(--package-path "$project_dir" --only-use-versions-from-resolved-file --configuration "$configuration")
if [[ "$universal" == true ]]; then
    args+=(--scratch-path "$build_dir/universal" --arch arm64 --arch x86_64)
fi
swift build "${args[@]}" --product KomadoHost
binary_dir="$(swift build "${args[@]}" --show-bin-path)"
output="$build_dir/Komado.app"
if [[ "$configuration" == release ]]; then output="$build_dir/Komado-release.app"; fi

stage="$(mktemp -d "$build_dir/.komado.XXXXXXXX")"
cleanup() {
    if [[ -e "$stage/previous.app" && ! -e "$output" ]]; then mv "$stage/previous.app" "$output"; fi
    rm -rf "$stage"
}
trap cleanup EXIT
app="$stage/disk/Komado.app"
framework="$app/Contents/Frameworks/LiveKitWebRTC.framework"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Frameworks" "$app/Contents/Resources"
cp "$project_dir/app/Info.plist" "$app/Contents/Info.plist"
cp "$project_dir/app/AppIcon.icns" "$app/Contents/Resources/AppIcon.icns"
cp "$binary_dir/KomadoHost" "$app/Contents/MacOS/KomadoHost"
ditto "$binary_dir/LiveKitWebRTC.framework" "$framework"
if [[ "$universal" == true ]]; then
    for arch in arm64 x86_64; do
        lipo "$app/Contents/MacOS/KomadoHost" -verify_arch "$arch"
        lipo "$framework/LiveKitWebRTC" -verify_arch "$arch"
    done
fi
sign=(--force --sign "$identity")
if [[ "$identity" != - && "$configuration" == release ]]; then sign+=(--options runtime --timestamp); fi
codesign "${sign[@]}" "$framework"
codesign "${sign[@]}" "$app"
codesign --verify --deep --strict "$app"

if [[ "$dmg" == true ]]; then
    ln -s /Applications "$stage/disk/Applications"
    hdiutil create -quiet -volname Komado -srcfolder "$stage/disk" -format UDZO "$stage/Komado.dmg"
    if [[ "$identity" != - ]]; then
        codesign --sign "$identity" --timestamp "$stage/Komado.dmg"
        codesign --verify --strict "$stage/Komado.dmg"
    fi
    hdiutil verify -quiet "$stage/Komado.dmg"
    mv -f "$stage/Komado.dmg" "$build_dir/Komado.dmg"
    printf 'Built %s\n' "$build_dir/Komado.dmg"
fi

if [[ -e "$output" ]]; then mv "$output" "$stage/previous.app"; fi
mv "$app" "$output"
printf 'Built %s\n' "$output"
