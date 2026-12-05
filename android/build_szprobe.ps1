# ============================================================================
# X176 Shizuku 探针：独立包，崩了也不影响主 App
# 用法：powershell -ExecutionPolicy Bypass -File build_szprobe.ps1
# ============================================================================
$ErrorActionPreference = 'Stop'
$ProgressPreference    = 'SilentlyContinue'

$jdk = 'C:\Program Files\JetBrains\PyCharm 2026.2.1\jbr'
$sdk = Join-Path $env:USERPROFILE 'android-sdk'
$bt  = Join-Path $sdk 'build-tools\35.0.0'
$aj  = Join-Path $sdk 'platforms\android-35\android.jar'
$env:JAVA_HOME = $jdk

$root   = $PSScriptRoot
$app    = Join-Path $root 'szprobe'
$out    = Join-Path $root 'out'
$b      = Join-Path $root 'build-szprobe'
$sjApi  = Join-Path $root 'libs\shizuku\shizuku-api.jar'
$sjProv = Join-Path $root 'libs\shizuku\shizuku-provider.jar'
$sjAidl = Join-Path $root 'libs\shizuku\shizuku-aidl.jar'
$minSdk = 26
$tgtSdk = 35
$apkFile = 'x176-szprobe.apk'

function Step($m) { Write-Host "==> $m" -ForegroundColor Cyan }
function Run($exe, $arr) {
    & $exe @arr
    if ($LASTEXITCODE -ne 0) { throw "FAILED ($LASTEXITCODE): $exe" }
}

foreach ($p in @($sjApi, $sjProv, $sjAidl, $aj)) { if (-not (Test-Path $p)) { throw "missing: $p" } }

Step 'clean'
if (Test-Path $b) { Remove-Item $b -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$b\gen", "$b\classes", "$b\dex" | Out-Null

Step 'aapt2 compile'
Run (Join-Path $bt 'aapt2.exe') @('compile', '--dir', (Join-Path $app 'res'), '-o', "$b\res.zip")

Step 'aapt2 link'
Run (Join-Path $bt 'aapt2.exe') @(
    'link', '-o', "$b\base.apk", '-I', $aj,
    '--manifest', (Join-Path $app 'AndroidManifest.xml'), "$b\res.zip",
    '--java', "$b\gen",
    '--min-sdk-version', "$minSdk", '--target-sdk-version', "$tgtSdk",
    '--version-code', '1', '--version-name', '0.1',
    '--auto-add-overlay'
)

Step 'javac'
$java = @(Get-ChildItem -Path (Join-Path $app 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$java += @(Get-ChildItem -Path "$b\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
Run (Join-Path $jdk 'bin\javac.exe') (@(
    '-encoding', 'UTF-8', '-source', '17', '-target', '17', '-nowarn',
    '-classpath', "$aj;$sjApi;$sjProv;$sjAidl", '-d', "$b\classes"
) + $java)

Step 'd8'
$c = @(Get-ChildItem -Path "$b\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName })
$c += @($sjApi, $sjProv, $sjAidl)
Run (Join-Path $bt 'd8.bat') (@('--release', '--lib', $aj, '--min-api', "$minSdk", '--output', "$b\dex") + $c)

Step 'assemble'
Copy-Item "$b\base.apk" "$b\packed.apk" -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::Open("$b\packed.apk", 'Update')
try {
    $old = $zip.GetEntry('classes.dex')
    if ($old) { $old.Delete() }
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, "$b\dex\classes.dex", 'classes.dex',
        [IO.Compression.CompressionLevel]::NoCompression) | Out-Null
} finally { $zip.Dispose() }

Step 'zipalign'
Run (Join-Path $bt 'zipalign.exe') @('-f', '-p', '4', "$b\packed.apk", "$b\aligned.apk")

Step 'sign'
$ks = Join-Path $root 'debug.keystore'
$apk = Join-Path $out $apkFile
if (-not (Test-Path $out)) { New-Item -ItemType Directory -Force -Path $out | Out-Null }
if (Test-Path $apk) { Remove-Item $apk -Force }
Run (Join-Path $bt 'apksigner.bat') @(
    'sign', '--ks', $ks, '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
    '--min-sdk-version', "$minSdk", '--out', $apk, "$b\aligned.apk"
)

Step 'verify'
Run (Join-Path $bt 'apksigner.bat') @('verify', $apk)

$kb = [math]::Round((Get-Item $apk).Length / 1KB, 0)
Write-Host ''
Write-Host "APK -> $apk  ($kb KB)" -ForegroundColor Green
