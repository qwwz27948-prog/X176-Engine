# ============================================================================
# 交叉编译 TinyCC (libtcc) 到 Android arm64
#   产物：tcc/build/arm64-v8a/libtcc.so
# ============================================================================
$ErrorActionPreference = 'Stop'

$sdk   = Join-Path $env:USERPROFILE 'android-sdk'
$ndk   = Join-Path $sdk 'ndk\android-ndk-r27c'
$clang = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$root  = $PSScriptRoot
$out   = Join-Path $root 'build\arm64-v8a'

if (-not (Test-Path $clang)) { throw "clang not found: $clang" }
New-Item -ItemType Directory -Force -Path $out | Out-Null

$args = @(
    '--target=aarch64-linux-android26',
    '-O2', '-fPIC', '-shared', '-w',
    '-DONE_SOURCE=1',
    '-DTCC_TARGET_ARM64',
    '-DTCC_ARM_A64',
    '-D_GNU_SOURCE',
    "-I$root",
    '-o', (Join-Path $out 'libtcc.so'),
    (Join-Path $root 'libtcc.c'),
    '-llog'
)

Write-Host '==> clang libtcc.c' -ForegroundColor Cyan
& $clang @args
if ($LASTEXITCODE -ne 0) { throw "FAILED ($LASTEXITCODE)" }

$f = Get-Item (Join-Path $out 'libtcc.so')
Write-Host ("==> libtcc.so  " + [math]::Round($f.Length / 1KB, 0) + " KB") -ForegroundColor Green
