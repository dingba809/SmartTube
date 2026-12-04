#!/usr/bin/env bash
set -euo pipefail

input=$1
output=$2
release_tag=$3
version_code=$((1000000 + GITHUB_RUN_NUMBER))
download_url="$GITHUB_SERVER_URL/$GITHUB_REPOSITORY/releases/download/$release_tag"
apksigner=$(find "$ANDROID_HOME/build-tools" -name apksigner -type f | sort -V | tail -1)
tools=$(dirname "${apksigner:?Android SDK build-tools are required}")

umask 077
keystore=$(mktemp "$RUNNER_TEMP/smarttube-signing.XXXXXX")
trap 'unlink "$keystore"' EXIT
printf '%s' "${FORK_APK_KEYSTORE:?Signing keystore is required}" | base64 --decode > "$keystore"
unset FORK_APK_KEYSTORE
mkdir -p "$output"

shopt -s nullglob
version_name=
package_pattern="^package: name='org[.]smarttube[.]stable' versionCode='$version_code' versionName='([^']+)'"
for abi in universal arm64-v8a armeabi-v7a x86; do
    apks=("$input"/*_"$abi".apk)
    if [[ ${#apks[@]} != 1 ]]; then
        echo "::error::Expected exactly one unsigned $abi APK."
        exit 1
    fi

    apk="$output/SmartTube_AI_$abi.apk"
    "$tools/zipalign" -P 16 -f 4 "${apks[0]}" "$apk"
    "$apksigner" sign --ks "$keystore" --ks-key-alias smarttube-ai \
        --ks-pass env:FORK_APK_KEY_PASSWORD --v4-signing-enabled false "$apk"
    signature=$("$apksigner" verify --print-certs "$apk")
    fingerprints=$(awk '/[Ss]igner.*certificate SHA-256 digest:/ && !/^Source Stamp/ {print tolower($NF)}' \
        <<< "$signature" | sort -u)
    if [[ "$fingerprints" != "$FORK_APK_CERT_SHA256" ]]; then
        echo "::error::Unexpected signing certificate for the $abi APK."
        exit 1
    fi

    badging=$("$tools/aapt" dump badging "$apk")
    if [[ ! "$badging" =~ $package_pattern ]]; then
        echo "::error::Unexpected application ID or version code in the $abi APK."
        exit 1
    fi
    apk_version=${BASH_REMATCH[1]}
    version_name=${version_name:-$apk_version}
    test "$version_name" = "$apk_version"
done

jq -n --arg url "$download_url" --arg version "$version_name" --argjson code "$version_code" '{
    package: {
        downloadUrl: ($url + "/SmartTube_AI_universal.apk"),
        downloadUrlList: [($url + "/SmartTube_AI_universal.apk")],
        "downloadUrlList_arm64-v8a": [($url + "/SmartTube_AI_arm64-v8a.apk"), ($url + "/SmartTube_AI_universal.apk")],
        "downloadUrlList_armeabi-v7a": [($url + "/SmartTube_AI_armeabi-v7a.apk"), ($url + "/SmartTube_AI_universal.apk")],
        downloadUrlList_x86: [($url + "/SmartTube_AI_x86.apk")],
        downloadUrlList_x86_64: [($url + "/SmartTube_AI_x86.apk")]
    },
    ($version): {
        versionCode: $code,
        changelog: ["SmartTube Stable with AI subtitle translation."],
        changelog_zh: ["同步 SmartTube 稳定版，保留 AI 字幕翻译。"]
    }
}' > "$output/smarttube-ai-stable.json"
