$ErrorActionPreference = 'Stop'
$ndk = $env:ANDROID_NDK_HOME
if (!$ndk) { $ndk = 'D:\Android\Sdk\ndk\30.0.16138531' }
$driver = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android31-clang++'
$clang = @("$driver.cmd", "$driver.exe") | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (!$clang) { throw "NDK compiler not found: $driver.cmd / .exe" }

$aidl = Join-Path $PSScriptRoot '..\third_party\aosp-effect-aidl-ndk'
$out = Join-Path $PSScriptRoot 'build'
$stage = Join-Path $out 'module'
$library = 'lib/libcodecinjector_spatializer.so'
$archive = Join-Path $out 'codecinjector-spatializer-webui.zip'
[void][IO.Directory]::CreateDirectory("$stage\lib")
$flags = @(
    '-std=c++20', '-O2', '-fPIC', '-shared', '-Wall', '-Werror',
    '-fno-exceptions', '-fno-rtti', '-fvisibility=hidden', '-mbranch-protection=standard',
    "-I$aidl\include", "-I$aidl\binder_ndk_cpp", "$PSScriptRoot\spatializer_zn.cpp",
    '-llog', '-ldl', '-lbinder_ndk', '-static-libstdc++',
    "-Wl,--version-script=$PSScriptRoot\exports.map", '-o', "$stage/$library"
)
& $clang @flags
if ($LASTEXITCODE -ne 0) { throw "clang++ exited with $LASTEXITCODE" }

# 无 BOM 的 LF 文本保证 Android 能直接解释脚本和模块配置。
$files = @('module.prop', 'zn_modules.txt', 'sepolicy.rule', 'action.sh')
$utf8 = [Text.UTF8Encoding]::new($false)
foreach ($file in $files) {
    $content = [IO.File]::ReadAllText("$PSScriptRoot\$file").Replace("`r", '')
    [IO.File]::WriteAllText("$stage\$file", $content, $utf8)
}
$web = Join-Path $PSScriptRoot 'webroot'
if (!(Test-Path "$web\index.html")) { throw "Missing $web\index.html" }
# 只打包当前源目录中的文件，不收录暂存目录的历史残留。
foreach ($item in Get-ChildItem -LiteralPath $web -File -Recurse) {
    $relative = $item.FullName.Substring($PSScriptRoot.Length + 1).Replace('\', '/')
    $target = Join-Path $stage $relative
    [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($target))
    Copy-Item -LiteralPath $item.FullName -Destination $target
    $files += $relative
}
# 清理旧命名归档，避免误刷历史版本；用 Python zipfile 显式写入 POSIX 路径与 UNIX 权限（action.sh 0755）。
$legacyZip = Join-Path $out 'codecinjector-spatializer.zip'
if (Test-Path -LiteralPath $legacyZip) { Remove-Item -LiteralPath $legacyZip -Force }
$tempZip = Join-Path $out ([IO.Path]::GetRandomFileName())
$entries = ($files + $library)
$pyScript = @'
import os, sys, zipfile
stage, out_zip = sys.argv[1], sys.argv[2]
entries = sys.argv[3:]
with zipfile.ZipFile(out_zip, 'w', compression=zipfile.ZIP_DEFLATED) as zf:
    for rel in entries:
        src = os.path.join(stage, rel.replace('/', os.sep))
        zi = zipfile.ZipInfo(rel)
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.create_system = 3  # Unix
        mode = 0o100755 if rel in ('action.sh', 'lib/libcodecinjector_spatializer.so') else 0o100644
        zi.external_attr = (mode & 0xFFFF) << 16
        with open(src, 'rb') as f:
            zf.writestr(zi, f.read())
'@
$pyScript | python - $stage $tempZip @entries
if ($LASTEXITCODE -ne 0) { throw "zip packaging failed with $LASTEXITCODE" }
Move-Item -LiteralPath $tempZip -Destination $archive -Force
Write-Output $archive
