#!/bin/sh
set -eu

if [ "$#" -lt 2 ] || [ "$#" -gt 3 ]; then
    echo "Usage: $0 ANDROID_SDK DEBUG_KEYSTORE [OUTPUT_APK]" >&2
    exit 2
fi

tools="$1/build-tools/36.0.0"
out=app/build/outputs/apk/release
unsigned="$out/app-release-unsigned.apk"
signed="${3:-$out/gcloud-ms0-local.apk}"

"$tools/apksigner" sign --ks "$2" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out "$signed" "$unsigned"
"$tools/apksigner" verify "$signed"
"$tools/zipalign" -c -P 16 4 "$signed"
python3 tools/ms0_elf_alignment.py "$signed"
printf '%s\n' "$signed"
