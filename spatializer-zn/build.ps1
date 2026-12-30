param(
    [string]$ReuseSo = ''
)
$ErrorActionPreference = 'Stop'

$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'D:\Android\Sdk' }
$ndk = if ($env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME } else { Join-Path $sdk 'ndk\30.0.16138531' }
$aidl = Join-Path $PSScriptRoot '..\third_party\aosp-effect-aidl-ndk'
$out = Join-Path $PSScriptRoot 'build'
$stage = Join-Path $out 'module'
if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
[void][IO.Directory]::CreateDirectory("$stage\lib")
[void][IO.Directory]::CreateDirectory("$stage\bin")

$versionLine = (Get-Content -LiteralPath "$PSScriptRoot\module.prop") | Where-Object { $_ -match '^version=' } | Select-Object -First 1
$version = ($versionLine -replace '^version=', '').Trim()
$archive = Join-Path $out "GalaxyBuds-SSC-HyperOS-spatializer-$version.zip"

$library = 'lib/libcodecinjector_spatializer.so'
if ($ReuseSo) {
    if (!(Test-Path -LiteralPath $ReuseSo)) { throw "ReuseSo not found: $ReuseSo" }
    Copy-Item -LiteralPath $ReuseSo -Destination "$stage\$library" -Force
} else {
    $driver = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android31-clang++'
    $clang = @("$driver.cmd", "$driver.exe") | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if (!$clang) { throw "NDK compiler not found: $driver.cmd / .exe (pass -ReuseSo to repackage without NDK)" }
    $flags = @(
        '-std=c++20', '-O2', '-fPIC', '-shared', '-Wall', '-Werror',
        '-fno-exceptions', '-fno-rtti', '-fvisibility=hidden', '-mbranch-protection=standard',
        "-I$aidl\include", "-I$aidl\binder_ndk_cpp", "$PSScriptRoot\spatializer_zn.cpp",
        '-llog', '-ldl', '-lbinder_ndk', '-static-libstdc++',
        "-Wl,--version-script=$PSScriptRoot\exports.map", '-o', "$stage/$library"
    )
    & $clang @flags
    if ($LASTEXITCODE -ne 0) { throw "clang++ exited with $LASTEXITCODE" }
}

# 编译蓝牙模式切换工具（LC3 / A2DP 一键切换）为轻量 DEX。
$androidJar = Get-ChildItem -Path (Join-Path $sdk 'platforms') -Filter 'android.jar' -Recurse -ErrorAction SilentlyContinue |
    Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
$d8 = Get-ChildItem -Path (Join-Path $sdk 'build-tools') -Filter 'd8.bat' -Recurse -ErrorAction SilentlyContinue |
    Sort-Object FullName | Select-Object -Last 1 -ExpandProperty FullName
if (!$androidJar -or !$d8) { throw "Missing android.jar or d8.bat under SDK: $sdk" }

$clsDir = Join-Path $out 'bt_cls'
$dexDir = Join-Path $out 'bt_dex'
Remove-Item -LiteralPath $clsDir,$dexDir -Recurse -Force -ErrorAction SilentlyContinue
[void][IO.Directory]::CreateDirectory($clsDir)
[void][IO.Directory]::CreateDirectory($dexDir)
javac --release 11 -encoding UTF-8 -cp $androidJar -d $clsDir "$PSScriptRoot\bt_mode\BtModeCli.java"
if ($LASTEXITCODE -ne 0) { throw "javac exited with $LASTEXITCODE" }
$classFiles = (Get-ChildItem -LiteralPath $clsDir -Recurse -Filter '*.class').FullName
& $d8 --min-api 31 --lib $androidJar --output $dexDir @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 exited with $LASTEXITCODE" }
$btDex = 'bin/bt_mode.dex'
Copy-Item -LiteralPath "$dexDir\classes.dex" -Destination "$stage\$btDex" -Force
Remove-Item -LiteralPath $clsDir,$dexDir -Recurse -Force -ErrorAction SilentlyContinue

# 无 BOM 的 LF 文本保证 Android 能直接解释脚本和模块配置。
$files = @('module.prop', 'zn_modules.txt', 'sepolicy.rule', 'action.sh')
$utf8 = [Text.UTF8Encoding]::new($false)
foreach ($file in $files) {
    $content = [IO.File]::ReadAllText("$PSScriptRoot\$file").Replace("`r", '')
    [IO.File]::WriteAllText("$stage\$file", $content, $utf8)
}
$web = Join-Path $PSScriptRoot 'webroot'
if (!(Test-Path "$web\index.html")) { throw "Missing $web\index.html" }
foreach ($item in Get-ChildItem -LiteralPath $web -File -Recurse) {
    $relative = $item.FullName.Substring($PSScriptRoot.Length + 1).Replace('\', '/')
    $target = Join-Path $stage $relative
    [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($target))
    Copy-Item -LiteralPath $item.FullName -Destination $target
    $files += $relative
}

Get-ChildItem -LiteralPath $out -Filter '*.zip' -ErrorAction SilentlyContinue | Remove-Item -Force
$tempZip = Join-Path $out ([IO.Path]::GetRandomFileName())
$entries = ($files + $library + $btDex)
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
