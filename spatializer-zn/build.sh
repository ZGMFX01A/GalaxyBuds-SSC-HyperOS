#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/30.0.16138531}"
compilers=("$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android31-clang++)
aidl="$here/../third_party/aosp-effect-aidl-ndk"
out="$here/build"
mkdir -p "$out"

# 优先使用 CI 传入的 tag 版本（MODULE_VERSION），未传时读取 module.prop，产物名与仓库对齐。
version="${MODULE_VERSION:-$(awk -F= '/^version=/{print $2; exit}' "$here/module.prop" | tr -d '\r')}"
archive="GalaxyBuds-SSC-HyperOS-spatializer-${version}.zip"

# 独立暂存本次模块，避免旧版文件进入 ZIP。
stage="$(mktemp -d "$out/module.XXXXXXXX")"
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/lib" "$stage/bin"

"${compilers[0]}" -std=c++20 -O2 -fPIC -shared -Wall -Werror \
    -fno-exceptions -fno-rtti -fvisibility=hidden -mbranch-protection=standard \
    -I"$aidl/include" -I"$aidl/binder_ndk_cpp" "$here/spatializer_zn.cpp" \
    -llog -ldl -lbinder_ndk -static-libstdc++ -Wl,--version-script="$here/exports.map" \
    -o "$stage/lib/libcodecinjector_spatializer.so"

# 编译蓝牙模式切换工具（LC3 / A2DP 一键切换）为轻量 DEX。
android_jar="$(find "$sdk/platforms" -maxdepth 2 -name android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
d8_bin="$(find "$sdk/build-tools" -maxdepth 2 -name d8 2>/dev/null | sort -V | tail -n 1 || true)"
if [[ -z "$android_jar" || -z "$d8_bin" ]]; then
    echo "Missing android.jar or d8 under ANDROID_SDK_ROOT=$sdk" >&2
    exit 1
fi
cls_dir="$stage/.bt_cls"
dex_dir="$stage/.bt_dex"
mkdir -p "$cls_dir" "$dex_dir"
javac --release 11 -encoding UTF-8 -cp "$android_jar" -d "$cls_dir" "$here/bt_mode/BtModeCli.java"
mapfile -t class_files < <(find "$cls_dir" -name '*.class' | sort)
"$d8_bin" --min-api 31 --lib "$android_jar" --output "$dex_dir" "${class_files[@]}"
cp "$dex_dir/classes.dex" "$stage/bin/bt_mode.dex"
rm -rf "$cls_dir" "$dex_dir"

for file in module.prop zn_modules.txt sepolicy.rule action.sh; do
    tr -d '\r' < "$here/$file" > "$stage/$file"
done
# 同步把暂存目录里的 module.prop 版本号更新为最终 version（不改动源码树）。
sed -i.bak "s/^version=.*/version=${version}/" "$stage/module.prop" && rm -f "$stage/module.prop.bak"
chmod 755 "$stage/action.sh"
chmod 644 "$stage/bin/bt_mode.dex"
cp -R "$here/webroot" "$stage/"

rm -f "$out"/codecinjector-spatializer*.zip "$out"/GalaxyBuds-SSC-HyperOS-spatializer-*.zip
(cd "$stage" && zip -qr "$archive" module.prop zn_modules.txt sepolicy.rule action.sh lib bin webroot)
mv "$stage/$archive" "$out/$archive"
echo "$out/$archive"
