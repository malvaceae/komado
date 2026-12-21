#!/bin/bash
set -euo pipefail

project_dir="$(cd "$(dirname "$0")" && pwd)"
build_dir="$project_dir/.build"
configuration=debug
universal=false
dmg=false
identity=
notary_profile=
build_number=

usage() {
    printf 'Usage: %s [--release] [--universal] [--dmg] [--sign identity] [--notarize keychain-profile] [--build-number number]\n' "$0" >&2
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --release) configuration=release ;;
        --universal) universal=true ;;
        --dmg) dmg=true; configuration=release; universal=true ;;
        --sign) shift; [[ -n "${1:-}" ]] || usage; identity="$1" ;;
        --notarize) shift; [[ -n "${1:-}" ]] || usage; notary_profile="$1" ;;
        --build-number) shift; [[ "${1:-}" =~ ^[1-9][0-9]{0,8}$ ]] || usage; build_number="$1" ;;
        *) usage ;;
    esac
    shift
done

if [[ -n "$notary_profile" && ( "$dmg" != true || -z "$identity" || "$identity" == - ) ]]; then
    printf 'Notarization requires --dmg and a Developer ID identity given with --sign.\n' >&2
    exit 2
fi
# 更新を判別できるよう、ビルド番号は既定でコミット数にして単調に増やす。
if [[ -z "$build_number" ]]; then
    build_number="$(git -C "$project_dir" rev-list --count HEAD 2>/dev/null || printf 1)"
fi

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
/usr/libexec/PlistBuddy -c "Set :CFBundleVersion $build_number" "$app/Contents/Info.plist"
cp "$project_dir/app/AppIcon.icns" "$app/Contents/Resources/AppIcon.icns"
cp "$binary_dir/KomadoHost" "$app/Contents/MacOS/KomadoHost"
# SwiftPMの既定のビルドシステムはSDKの版に対応OSの下限を記録し、macOSが古いSDK向けの互換表示で描くため、実際に使ったSDKの版に直す。
minimum_system="$(/usr/libexec/PlistBuddy -c "Print :LSMinimumSystemVersion" "$app/Contents/Info.plist")"
sdk_version="$(xcrun --sdk macosx --show-sdk-version)"
xcrun vtool -set-build-version macos "$minimum_system" "$sdk_version" -replace \
    -output "$app/Contents/MacOS/KomadoHost" "$app/Contents/MacOS/KomadoHost" \
    2> >(grep -v "code signature will be invalid" >&2)
ditto "$binary_dir/LiveKitWebRTC.framework" "$framework"
if [[ "$universal" == true ]]; then
    for arch in arm64 x86_64; do
        lipo "$app/Contents/MacOS/KomadoHost" -verify_arch "$arch"
        lipo "$framework/LiveKitWebRTC" -verify_arch "$arch"
    done
fi
sign=(--force --sign "$identity")
# 公証にはHardened Runtimeと時刻の記録が必要になる。自己署名の証明書ではTeam IDがなくライブラリの検証で読み込めないため付けない。
if [[ -n "$notary_profile" ]]; then sign+=(--options runtime --timestamp); fi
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
    if [[ -n "$notary_profile" ]]; then
        xcrun notarytool submit "$stage/Komado.dmg" --keychain-profile "$notary_profile" --wait
        # ディスクイメージに付けた公証の記録は中のアプリにも有効なので、取り出したアプリにも付ける。
        xcrun stapler staple "$stage/Komado.dmg"
        xcrun stapler staple "$app"
        xcrun stapler validate "$stage/Komado.dmg"
        spctl --assess --type open --context context:primary-signature --verbose "$stage/Komado.dmg"
        spctl --assess --type execute --verbose "$app"
    fi
    mv -f "$stage/Komado.dmg" "$build_dir/Komado.dmg"
    printf 'Built %s\n' "$build_dir/Komado.dmg"
fi

if [[ -e "$output" ]]; then mv "$output" "$stage/previous.app"; fi
mv "$app" "$output"
printf 'Built %s\n' "$output"
