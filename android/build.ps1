# ============================================================================
# X176 Engine - manual build pipeline (no Gradle / AGP / Maven)
#   aapt2 -> javac -> d8 -> zipalign -> apksigner
# usage: powershell -ExecutionPolicy Bypass -File build.ps1
# ============================================================================
$ErrorActionPreference = 'Stop'
$ProgressPreference    = 'SilentlyContinue'

$jdk = 'C:\Program Files\JetBrains\PyCharm 2026.2.1\jbr'
$sdk = Join-Path $env:USERPROFILE 'android-sdk'
$bt  = Join-Path $sdk 'build-tools\35.0.0'
$aj  = Join-Path $sdk 'platforms\android-35\android.jar'

$env:JAVA_HOME = $jdk

$root    = $PSScriptRoot
$app     = Join-Path $root 'app'
$b       = Join-Path $root 'build'
$out     = Join-Path $root 'out'
$minSdk  = 26
$tgtSdk  = 35
$verCode = 1
$verName = '0.1.0-m0'
$apkName = 'x176-engine-m0-debug.apk'

function Step($msg) { Write-Host "==> $msg" -ForegroundColor Cyan }
function Run($exe, $argsArr) {
    & $exe @argsArr
    if ($LASTEXITCODE -ne 0) { throw "FAILED ($LASTEXITCODE): $exe $($argsArr -join ' ')" }
}

Step 'prepare dirs'
if (Test-Path $b) { Remove-Item $b -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$b\gen", "$b\classes", "$b\dex", $out | Out-Null

Step 'aapt2 compile (resources)'
Run (Join-Path $bt 'aapt2.exe') @(
    'compile', '--dir', (Join-Path $app 'res'), '-o', "$b\res.zip"
)

Step 'aapt2 link (link + R.java)'
Run (Join-Path $bt 'aapt2.exe') @(
    'link',
    '-o', "$b\base.apk",
    '-I', $aj,
    '--manifest', (Join-Path $app 'AndroidManifest.xml'),
    "$b\res.zip",
    '--java', "$b\gen",
    '--min-sdk-version', "$minSdk",
    '--target-sdk-version', "$tgtSdk",
    '--version-code', "$verCode",
    '--version-name', "$verName",
    '--auto-add-overlay'
)

Step 'javac'
$srcFiles = @(Get-ChildItem -Path (Join-Path $app 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$rFiles   = @(Get-ChildItem -Path "$b\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$allJava  = $srcFiles + $rFiles
Write-Host "    java files: $($allJava.Count)"
Run (Join-Path $jdk 'bin\javac.exe') (@(
    '-encoding', 'UTF-8', '-source', '17', '-target', '17', '-nowarn',
    '-classpath', $aj, '-d', "$b\classes"
) + $allJava)

Step 'd8 (dex)'
$classFiles = @(Get-ChildItem -Path "$b\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName })
Write-Host "    class files: $($classFiles.Count)"
Run (Join-Path $bt 'd8.bat') (@(
    '--release', '--lib', $aj, '--min-api', "$minSdk", '--output', "$b\dex"
) + $classFiles)

Step 'inject classes.dex into apk'
Copy-Item "$b\base.apk" "$b\unaligned.apk" -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$b\unaligned.apk", 'Update')
try {
    $existing = $zip.GetEntry('classes.dex')
    if ($existing) { $existing.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, "$b\dex\classes.dex", 'classes.dex',
        [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
} finally { $zip.Dispose() }

Step 'zipalign (4 byte)'
Run (Join-Path $bt 'zipalign.exe') @('-f', '-p', '4', "$b\unaligned.apk", "$b\aligned.apk")

Step 'keystore'
$ks = Join-Path $root 'debug.keystore'
if (-not (Test-Path $ks)) {
    Run (Join-Path $jdk 'bin\keytool.exe') @(
        '-genkeypair', '-v', '-keystore', $ks, '-storepass', 'android',
        '-keypass', 'android', '-alias', 'androiddebugkey',
        '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
        '-dname', 'CN=X176 Debug,O=X176,C=CN'
    )
    Write-Host '    generated debug.keystore'
} else {
    Write-Host '    reusing debug.keystore'
}

Step 'apksigner sign'
$apk = Join-Path $out $apkName
if (Test-Path $apk) { Remove-Item $apk -Force }
Run (Join-Path $bt 'apksigner.bat') @(
    'sign', '--ks', $ks, '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
    '--min-sdk-version', "$minSdk", '--out', $apk, "$b\aligned.apk"
)

Step 'verify'
Run (Join-Path $bt 'apksigner.bat') @('verify', '--print-certs', $apk)

$size = [math]::Round((Get-Item $apk).Length / 1KB, 1)
Write-Host ''
Write-Host "BUILD OK -> $apk  ($size KB)" -ForegroundColor Green
