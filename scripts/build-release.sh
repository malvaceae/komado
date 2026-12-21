#!/bin/bash
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
output="$root/build/release"

if [[ -n "$(git -C "$root" status --porcelain --untracked-files=no)" ]]; then
    printf 'Commit or stash tracked changes before building a release.\n' >&2
    exit 1
fi

mac_version="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$root/macos/app/Info.plist")"
android_version="$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' "$root/android/app/build.gradle.kts")"
if [[ -z "$mac_version" || "$mac_version" != "$android_version" ]]; then
    printf 'Version mismatch: macOS %s, Android %s\n' "$mac_version" "$android_version" >&2
    exit 1
fi
version="$mac_version"

# 未署名のAPKは端末に入れられないため、署名の設定がなければビルドを始めない。
gradle_properties="${GRADLE_USER_HOME:-$HOME/.gradle}/gradle.properties"
for name in KOMADO_RELEASE_STORE_FILE KOMADO_RELEASE_STORE_PASSWORD KOMADO_RELEASE_KEY_ALIAS KOMADO_RELEASE_KEY_PASSWORD; do
    if [[ -z "${!name:-}" ]] && ! grep -q "^$name=." "$gradle_properties" 2>/dev/null; then
        printf '%s is not set in the environment or %s\n' "$name" "$gradle_properties" >&2
        exit 1
    fi
done
command -v apksigner >/dev/null || { printf 'apksigner from Android SDK Build-Tools is required.\n' >&2; exit 1; }

"$root/macos/build-app.sh" --dmg "$@"
"$root/android/gradlew" -p "$root/android" --quiet :app:assembleRelease
apk="$root/android/app/build/outputs/apk/release/app-release.apk"
apksigner verify "$apk"

rm -rf "$output"
mkdir -p "$output"
cp "$root/macos/.build/Komado.dmg" "$output/Komado-$version.dmg"
cp "$apk" "$output/komado-v$version.apk"
(cd "$output" && shasum -a 256 "Komado-$version.dmg" "komado-v$version.apk")
printf 'Built release v%s in %s\n' "$version" "$output"
