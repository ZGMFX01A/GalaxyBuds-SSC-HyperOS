#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
ndk="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/30.0.16138531}"
compilers=("$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android31-clang++)
aidl="$here/../third_party/aosp-effect-aidl-ndk"
out="$here/build"
mkdir -p "$out"
# 独立暂存本次模块，避免旧版文件进入 ZIP。
stage="$(mktemp -d "$out/module.XXXXXXXX")"
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/lib"
"${compilers[0]}" -std=c++20 -O2 -fPIC -shared -Wall -Werror \
    -fno-exceptions -fno-rtti -fvisibility=hidden -mbranch-protection=standard \
    -I"$aidl/include" -I"$aidl/binder_ndk_cpp" "$here/spatializer_zn.cpp" \
    -llog -ldl -lbinder_ndk -static-libstdc++ -Wl,--version-script="$here/exports.map" \
    -o "$stage/lib/libcodecinjector_spatializer.so"
for file in module.prop zn_modules.txt sepolicy.rule action.sh; do
    tr -d '\r' < "$here/$file" > "$stage/$file"
done
chmod 755 "$stage/action.sh"
cp -R "$here/webroot" "$stage/"
archive=codecinjector-spatializer-webui.zip
(cd "$stage" && zip -qr "$archive" module.prop zn_modules.txt sepolicy.rule action.sh lib webroot)
mv "$stage/$archive" "$out/$archive"
echo "$out/$archive"
