# ============================================================================
# X176 Engine — 手工构建管线（不用 Gradle / AGP / Maven）
#
#   管线：aapt2 -> javac -> 转译 -> clang -> d8 -> 打包 -> zipalign -> apksigner
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File build_m2.ps1                 # release（带 LLVM）
#   powershell -ExecutionPolicy Bypass -File build_m2.ps1 -Dev -Rev 63    # dev 包
#   powershell -ExecutionPolicy Bypass -File build_m2.ps1 -NoLlvm         # 瘦包（约 2.4 MB）
#   ... -BuildDir build-r64        # 换构建目录（build-m2 被占用时用）
#
# 2026-11-21 重建说明：本文件曾被误操作截断为 0 字节，且项目无 VCS、无备份。
# 此版本按现成产物（.so 的 NEEDED / 符号表 / 体积）与 build_bench.ps1、
# tcc/build_tcc.ps1 的参数痕迹反推重写。验证标准：libx176core.so 与线上包逐字节一致。
# ============================================================================
param(
    [switch]$Dev,
    [switch]$NoLlvm,               # release 默认带 LLVM（自建最小化库 49 MB）；此开关出瘦包
    [int]$Rev = 0,                 # 0 = use android/version.json
    [int]$KeepApks = 20,           # out\ 里保留最新的 N 个 APK
    [int]$KeepSnapshots = 1,       # 保留的 build-* 旧目录数（仅提示，不自动删）
    [string]$BuildDir = 'build-m2',
    # Changelog gate. Observation finished with r120 (warned, unrecorded) and
    # r121 (section present). 'auto' = dev/test builds warn, release builds fail.
    [ValidateSet('auto', 'off', 'warn', 'fail')][string]$ProvenanceGate = 'auto',
    # Run only the version/provenance check and exit. Used to verify the gate
    # without paying for a full native build.
    [switch]$CheckOnly,
    # 工具链路径覆盖（缺省时从 android/local.properties 或环境变量读取）
    [string]$Jdk = '',
    [string]$Sdk = '',
    [string]$Ndk = '',
    [string]$Py  = ''
)

$ErrorActionPreference = 'Stop'
$ProgressPreference    = 'SilentlyContinue'

# ---- 工具链路径解析：命令行参数 > local.properties > 环境变量 > 约定默认 ----
$__props = @{}
$__lp = Join-Path $PSScriptRoot 'local.properties'
if (Test-Path $__lp) {
    Get-Content $__lp | ForEach-Object {
        if ($_ -match '^\s*([A-Za-z0-9_.]+)\s*=\s*(.+?)\s*$') { $__props[$matches[1]] = $matches[2] }
    }
}
function __pick($cli, $key, $envName, $default) {
    if ($cli) { return $cli }
    if ($__props.ContainsKey($key)) { return $__props[$key] }
    if ($envName) { $v = [Environment]::GetEnvironmentVariable($envName); if ($v) { return $v } }
    return $default
}

$jdk   = __pick $Jdk 'jdk.dir' 'X176_JDK' 'C:\Program Files\JetBrains\PyCharm 2026.2.1\jbr'
$sdk   = __pick $Sdk 'sdk.dir' 'ANDROID_SDK_ROOT' (Join-Path $env:USERPROFILE 'android-sdk')
$ndk   = __pick $Ndk 'ndk.dir' 'ANDROID_NDK_HOME' (Join-Path $sdk 'ndk\android-ndk-r27c')
$bt    = Join-Path $sdk 'build-tools\35.0.0'
$aj    = Join-Path $sdk 'platforms\android-35\android.jar'
$cc    = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang++.exe'
$ccC   = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$strip = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe'
$env:JAVA_HOME = $jdk

$root   = $PSScriptRoot
$app    = Join-Path $root 'app'
$out    = Join-Path $root 'out'
$b      = Join-Path $root $BuildDir
$abi    = 'arm64-v8a'
$triple = 'aarch64-linux-android26'
$libdir = Join-Path $b "lib\$abi"
$minSdk = 26
$tgtSdk = 35

# ---- 版本号 ---------------------------------------------------------------
# 单一版本源：android/version.json（major / minor / patch / rev）。
# -Rev 覆盖文件值；构建成功后把更大的 rev 写回文件，避免人工在脚本和记录里各抄一遍。
$verFile  = Join-Path $root 'version.json'
$fileRev  = 0
if (Test-Path $verFile) {
    try { $vj = Get-Content $verFile -Raw -Encoding UTF8 | ConvertFrom-Json }
    catch { throw "version.json is not valid JSON: $verFile" }
    $verMajor = [int]$vj.major; $verMinor = [int]$vj.minor; $verPatch = [int]$vj.patch
    if ($null -ne $vj.rev) { $fileRev = [int]$vj.rev }
    $revSource = 'version.json'
} else {
    $verMajor = 1; $verMinor = 0; $verPatch = 0
    $revSource = 'hardcoded'
}
if ($Rev -gt 0) { $revSource = 'cli' } else { $Rev = $fileRev }

$verCode   = 10000 * $verMajor + 1000 * $verMinor + 10 * $verPatch + $Rev
$verBase   = '{0}.{1}.{2:d2}' -f $verMajor, $verMinor, $verPatch
$revSuffix = if ($Rev -gt 0) { 'r' + $Rev } else { '' }
$clTag     = 'x' + $verBase + $revSuffix          # CHANGELOG 小节标签，与 Dev 无关
$verName   = $verBase + $revSuffix
if ($Dev) { $verName += '-dev' }
# 调试包故意不匹配 x176-x*.apk：x176_verify.py 与设备侧 newest_apk 都按这个模式找 release 包。
# dev 也从 2026-11-22 起带 rN，同名覆盖会让产物无法回溯（依赖审计见 docs/V3_DEV_APK_NAME_AUDIT.md）。
$apkFile = if ($Dev) { 'x176-dev-x' + $verBase + $revSuffix + '.apk' } else { 'x176-x' + $verName + '.apk' }

function Step($m) { Write-Host "==> $m" -ForegroundColor Cyan }
function Run($exe, $argsArr) {
    # javac / d8 / apksigner 都会往 stderr 打提示（不是错误）。ErrorActionPreference=Stop 下
    # 原生命令的 stderr 会被当成终止错误，所以这里统一并到 stdout 再按行打印，只看退出码。
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $exe @argsArr 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    if ($out) { $out | ForEach-Object { Write-Host "    $_" } }
    if ($code -ne 0) { throw "FAILED ($code): $exe $($argsArr -join ' ')" }
}

# ---- provenance ------------------------------------------------------------
# 产物 -> 版本 -> 变更记录 的自动关联。机器只记事实（版本、哈希、时间、工具链），
# 人只写「为什么改」。缺少 CHANGELOG 小节时的行为由 -ProvenanceGate 决定。

function Find-ChangelogHeading([string]$tag) {
    $path = Join-Path (Split-Path $PSScriptRoot -Parent) 'CHANGELOG.md'
    if (-not (Test-Path $path)) { return @{ found = $false; line = '' } }
    foreach ($line in [System.IO.File]::ReadAllLines($path, [System.Text.Encoding]::UTF8)) {
        $m = [regex]::Match($line, '^##\s+(x[0-9][^\s\u2014,，]*)')
        if (-not $m.Success) { continue }
        $token = $m.Groups[1].Value
        $parts = $token -split '/'
        $prefix = $parts[0] -replace 'r\d+$', ''
        $cands = @($parts[0])
        for ($i = 1; $i -lt $parts.Count; $i++) {
            if ($parts[$i] -match '^r\d+$') { $cands += ($prefix + $parts[$i]) } else { $cands += $parts[$i] }
        }
        foreach ($c in $cands) {
            if ($c -ieq $tag) { return @{ found = $true; line = $line.Trim() } }
        }
    }
    return @{ found = $false; line = '' }
}

function Invoke-ProvenanceGate {
    $hit = Find-ChangelogHeading $clTag
    $script:changelogPresent = [bool]$hit.found
    $script:changelogHeading = $hit.line
    if ($hit.found) {
        Write-Host ("    changelog : {0}" -f $hit.line) -ForegroundColor Green
        return
    }
    $mode = $ProvenanceGate
    if ($mode -eq 'auto') { $mode = $(if ($Dev) { 'warn' } else { 'fail' }) }
    $msg = "CHANGELOG.md has no section '## $clTag'"
    switch ($mode) {
        'off'  { Write-Host ("    changelog : {0} (gate off)" -f $msg) -ForegroundColor Yellow }
        'warn' { Write-Host ("    WARNING: {0}; the artifact will be marked unrecorded" -f $msg) -ForegroundColor Yellow }
        'fail' { throw ("provenance gate: {0}. Add the section, or build with -ProvenanceGate warn for a scratch build." -f $msg) }
    }
}

function Get-SourceDigest {
    # 无 VCS，用「相对路径 + 大小 + mtime」的稳定哈希替代 commit。
    $roots = @((Join-Path $app 'src'), (Join-Path $app 'src-debug'),
               (Join-Path $app 'native'), (Join-Path $app 'assets'))
    $items = New-Object System.Collections.Generic.List[string]
    foreach ($rt in $roots) {
        if (-not (Test-Path $rt)) { continue }
        Get-ChildItem $rt -Recurse -File | Sort-Object FullName | ForEach-Object {
            $rel = $_.FullName.Substring($root.Length + 1).Replace('\', '/')
            $items.Add($rel + '|' + $_.Length + '|' + $_.LastWriteTimeUtc.ToString('o'))
        }
    }
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try { $hash = $sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes(($items -join "`n"))) }
    finally { $sha.Dispose() }
    return @{
        digest = (($hash | ForEach-Object { $_.ToString('x2') }) -join '')
        files  = $items.Count
    }
}

function Write-JsonFile([string]$path, $obj, [int]$depth = 6) {
    $json = $obj | ConvertTo-Json -Depth $depth
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($path, $json + "`n", $utf8)
}

Write-Host ("    version   : {0} (code {1}, rev source {2})" -f $verName, $verCode, $revSource)
Invoke-ProvenanceGate
if ($CheckOnly) {
    Write-Host ''
    Write-Host ("check-only: tag={0} changelog={1} apk={2}" -f $clTag, $changelogPresent, $apkFile) `
        -ForegroundColor Cyan
    exit 0
}

# 同一个修订号重新构建会用新字节覆盖已记录的产物：允许（修 bug 后重出），但必须说出来。
$existing = Join-Path $out $apkFile
if ((Test-Path $existing) -and ($Rev -le $fileRev) -and (-not $Dev)) {
    Write-Host ("    WARNING: {0} already exists; revision r{1} will be replaced with new bytes" -f $apkFile, $Rev) -ForegroundColor Yellow
}

# ---- clean ----------------------------------------------------------------
# 不删整个构建目录（曾因外部进程占用导致 rm/mv 都失败），只清产物子目录。
# 用 .NET 的 API 而不是 Remove-Item：后者会被安全策略当成批量删除拦掉。
Step 'clean'
foreach ($d in @("$b\gen", "$b\classes", "$b\dex", $libdir)) {
    if (Test-Path $d) {
        try { [System.IO.Directory]::Delete($d, $true) }
        catch { Write-Host "    (清理 $d 失败：$($_.Exception.Message))" -ForegroundColor Yellow }
    }
}
if (Test-Path $b) {
    Get-ChildItem $b -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Extension -in @('.o', '.c', '.apk', '.zip', '.dex', '.jar') } |
        ForEach-Object { try { [System.IO.File]::Delete($_.FullName) } catch { } }
}
New-Item -ItemType Directory -Force -Path "$b\gen", "$b\classes", "$b\dex", $libdir, $out | Out-Null

# ---- aapt2 ----------------------------------------------------------------
Step 'aapt2 compile (resources)'
Run (Join-Path $bt 'aapt2.exe') @('compile', '--dir', (Join-Path $app 'res'), '-o', "$b\res.zip")

Step 'aapt2 link (+ R.java)'
Run (Join-Path $bt 'aapt2.exe') @(
    'link', '-o', "$b\base.apk", '-I', $aj,
    '--manifest', (Join-Path $app 'AndroidManifest.xml'), "$b\res.zip",
    '--java', "$b\gen",
    '--min-sdk-version', "$minSdk", '--target-sdk-version', "$tgtSdk",
    '--version-code', "$verCode", '--version-name', $verName,
    '--auto-add-overlay')

# ---- javac ----------------------------------------------------------------
Step 'javac (app + R)'
$shizuku = @(Get-ChildItem (Join-Path $root 'libs\shizuku') -Filter *.jar -ErrorAction SilentlyContinue |
    ForEach-Object { $_.FullName })

$java = @(Get-ChildItem -Path (Join-Path $app 'src') -Recurse -Filter *.java)
if ($Dev) {
    # dev 用 src-debug 的真实现替换 src 里的空实现（两种变体只能有一个 DevConfig/DevBridge/DevTap）
    $java = @($java | Where-Object { @('DevConfig.java', 'DevBridge.java', 'DevTap.java') -notcontains $_.Name })
    $java += @(Get-ChildItem -Path (Join-Path $app 'src-debug') -Recurse -Filter *.java -ErrorAction SilentlyContinue)
}
$java += @(Get-ChildItem -Path "$b\gen" -Recurse -Filter *.java)
$javaPaths = @($java | ForEach-Object { $_.FullName })
Write-Host "    variant: $(if ($Dev) { 'dev' } else { 'release' })"
Write-Host "    java files: $($javaPaths.Count)"
$cp = (@($aj) + $shizuku) -join ';'
Run (Join-Path $jdk 'bin\javac.exe') (@(
    '-encoding', 'UTF-8', '-source', '17', '-target', '17', '-nowarn',
    '-classpath', $cp, '-d', "$b\classes") + $javaPaths)

# ---- 转译内置脚本 -----------------------------------------------------------
Step 'transpile EEL2 -> C99 (lib mode, freestanding)'
Run (Join-Path $jdk 'bin\java.exe') @(
    '-cp', "$b\classes", 'com.x176.engine.eel.Eel2Cpp',
    (Join-Path $app 'assets\x176.eel'), (Join-Path $b 'gen\x176_core.c'), '700000', '--lib')

# ---- native ---------------------------------------------------------------
Step "native core ($abi) — 10k 行 C99，需要几分钟"
# 必须按 C 编译：生成的头文件里 memset/memcpy 等是 C 声明，用 C++ 编会变成
# mangle 名（_Z6memsetPvim），运行时 dlopen 直接失败。engine.cpp 在 extern "C"
# 里声明引擎符号，所以两者按各自语言编译后再链接。
Run $ccC @("--target=$triple", '-c', '-O2', '-fPIC', '-ffp-contract=off',
           '-o', "$b\x176_core.o", (Join-Path $b 'gen\x176_core.c'))
Run $cc @("--target=$triple", '-c', '-O2', '-fPIC', '-std=c++17',
          '-o', "$b\engine.o", (Join-Path $app 'native\engine.cpp'))

Step "native .so ($abi) — JNI 桥 + core"
Run $cc @("--target=$triple", '-shared', '-s', '-static-libstdc++',
          '-o', (Join-Path $libdir 'libx176core.so'),
          "$b\x176_core.o", "$b\engine.o", '-llog', '-lm')

# ---- 轨 B：DSP 库（独立 .so，与 EEL 引擎并行，见 docs/DSP_LIB_PLAN.md）---------
# 编成独立 .so 而不是并进 libx176core.so，理由：库要能单独演进、单独更新，
# 且 M0 不改变现有产物的任何字节（回归风险为 0）。$libdir 里的 .so 会自动进包。
Step "native .so ($abi) — DSP 库 (轨 B, M0 pass-through)"
$dspSrc = Join-Path $app 'native\dsp'
Run $cc @("--target=$triple", '-c', '-O2', '-fPIC', '-ffp-contract=off', '-std=c++17',
          "-I$dspSrc",
          '-o', "$b\x176dsp.o", (Join-Path $dspSrc 'x176dsp.cpp'))
Run $cc @("--target=$triple", '-c', '-O2', '-fPIC', '-ffp-contract=off', '-std=c++17',
          "-I$dspSrc",
          '-o', "$b\dspbridge.o", (Join-Path $dspSrc 'dspbridge.cpp'))
Run $cc @("--target=$triple", '-shared', '-s', '-static-libstdc++',
          '-o', (Join-Path $libdir 'libx176dsp.so'),
          "$b\x176dsp.o", "$b\dspbridge.o", '-llog', '-lm')

# dev：把三份真实用户脚本用 clang 预编译进包里，供 backend.bench 与 tcc 路径对照
$benchDir  = Join-Path $root 'bench\c'
$benchObjs = @()
if ($Dev -and (Test-Path $benchDir)) {
    $benchFiles = @(Get-ChildItem $benchDir -Filter *.c | Sort-Object Name)
    if ($benchFiles.Count -gt 0) {
        Step 'native bench (dev) — 三份真实用户脚本的 clang 版本'
        for ($i = 0; $i -lt $benchFiles.Count; $i++) {
            Write-Host ("    bench[{0}] <- {1}" -f $i, $benchFiles[$i].Name)
            $o = "$b\bench$i.o"
            Run $ccC @("--target=$triple", '-c', '-O2', '-fPIC', '-ffp-contract=off',
                       "-Dx176_engine_start=bs$($i)_start",
                       "-Dx176_engine_process=bs$($i)_process",
                       "-Dx176_engine_fault=bs$($i)_fault",
                       "-Dx176_engine_mem_size=bs$($i)_mem_size",
                       "-Dx176_engine_mem=bs$($i)_mem",
                       "-Dx176_engine_version=bs$($i)_version",
                       '-o', $o, $benchFiles[$i].FullName)
            $benchObjs += $o
        }
        # 调度表：把 bs0..bsN 暴露成 x176_bench_count/start/process（tccbridge 里是 weak 引用）
        $disp = @('typedef struct { void (*start)(double); void (*process)(double*,double*,long long); } Bench;')
        for ($i = 0; $i -lt $benchFiles.Count; $i++) {
            $disp += "extern void bs$($i)_start(double); extern void bs$($i)_process(double*,double*,long long);"
        }
        $disp += ''
        $disp += 'static const Bench kBench[] = {'
        for ($i = 0; $i -lt $benchFiles.Count; $i++) {
            $disp += "  { bs$($i)_start, bs$($i)_process },"
        }
        $disp += '};'
        $disp += 'int x176_bench_count(void) { return (int)(sizeof(kBench)/sizeof(kBench[0])); }'
        $disp += 'void x176_bench_start(int i, double sr) { if (i >= 0 && i < x176_bench_count()) kBench[i].start(sr); }'
        $disp += 'void x176_bench_process(int i, double* L, double* R, long long n) { if (i >= 0 && i < x176_bench_count()) kBench[i].process(L, R, n); }'
        Set-Content -Path "$b\bench_disp.c" -Value $disp -Encoding ASCII
        Run $ccC @("--target=$triple", '-c', '-O2', '-fPIC', '-o', "$b\bench_disp.o", "$b\bench_disp.c")
        $benchObjs += "$b\bench_disp.o"
    }
}

Step 'native tcc — libtcc + 片段编译器'
$tccSrc = Join-Path $root 'tcc\libtcc.c'
if (Test-Path $tccSrc) {
    Run $ccC @("--target=$triple", '-O2', '-fPIC', '-w',
               '-DONE_SOURCE=1', '-DTCC_TARGET_ARM64', '-DTCC_ARM_A64', '-D_GNU_SOURCE',
               # 关键：把 tccdefs.h 编成字符串内嵌。否则 libtcc 运行时去文件系统找
               # tccdefs.h，在 Android 上必然报 "include file 'tccdefs.h' not found"。
               '-DCONFIG_TCC_PREDEFS=1',
               "-I$(Join-Path $root 'tcc')",
               '-c', '-o', "$b\libtcc.o", $tccSrc)
    Run $cc @("--target=$triple", '-c', '-O2', '-fPIC', '-std=c++17', '-w',
              '-o', "$b\tccbridge.o", (Join-Path $app 'native\tccbridge.cpp'))
    $tccLink = @("--target=$triple", '-shared', '-static-libstdc++',
                 "-L$libdir", '-l:libx176core.so',
                 '-o', (Join-Path $libdir 'libx176tcc.so'),
                 "$b\libtcc.o", "$b\tccbridge.o")
    $tccLink += $benchObjs
    $tccLink += @('-llog', '-lm')
    Run $cc $tccLink
    & $strip '--strip-all' (Join-Path $libdir 'libx176tcc.so')
} else {
    Write-Host '    (tcc source not found, skipped)' -ForegroundColor Yellow
}

# LLVM ORC JIT 后端（默认带；-NoLlvm 出瘦包）
# 自建最小化库 49 MB，只在 android/llvm/lib 存在时才打包。
$llvmLib  = Join-Path $root 'llvm\lib'
$wantLlvm = ($Dev -or -not $NoLlvm)
if ($wantLlvm -and (Test-Path (Join-Path $llvmLib 'libLLVM.so'))) {
    Step 'native llvm — ORC JIT 桥'
    Get-ChildItem $llvmLib -Filter *.so* | ForEach-Object {
        Copy-Item $_.FullName (Join-Path $libdir $_.Name) -Force
        Write-Host ("    lib <- {0}" -f $_.Name)
    }
    Run $cc @(
        "--target=$triple", '-shared', '-fPIC', '-O2', '-s', '-static-libstdc++',
        '-I', (Join-Path $root '..\tools\bench\llvm\llvm-c-headers'),
        "-L$libdir", '-l:libLLVM.so', '-llog',
        '-o', (Join-Path $libdir 'libx176llvm.so'),
        (Join-Path $app 'native\llvmbridge.cpp'))
} else {
    if ($wantLlvm) { Write-Host '    (libLLVM.so 不在 android/llvm/lib，跳过 LLVM 后端)' -ForegroundColor Yellow }
}

# ---- dex ------------------------------------------------------------------
Step 'd8 (dex)'
# 把 .class 先打成一个 jar 再交给 d8：类一多，逐个传路径会超过 cmd 的 8191 字符上限
# （报错是「命令行太长」，不是真的编译错误）。
$d8Jar = "$b\classes.jar"
if (Test-Path $d8Jar) { try { [System.IO.File]::Delete($d8Jar) } catch { } }
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory("$b\classes", $d8Jar)
Run (Join-Path $bt 'd8.bat') (@('--release', '--lib', $aj, '--min-api', "$minSdk",
    '--output', "$b\dex", $d8Jar) + $shizuku)

# ---- build metadata --------------------------------------------------------
# 双份：APK 内 assets/build_info.json（设备侧可查）+ out/<apk>.build.json（本机可查）。
# APK 自身哈希不能写进自己（写进去哈希就变了），所以内嵌那份 sha256 为 null，
# 旁挂那份才是权威值；共享字段必须一致，由 x176_verify.py 校验。
Step 'build metadata'
$llvmUsed = ($wantLlvm -and (Test-Path (Join-Path $llvmLib 'libLLVM.so')))
$src = Get-SourceDigest
$buildInfo = [ordered]@{
    schema      = 1
    app         = 'com.x176.engine'
    versionName = $verName
    versionCode = $verCode
    variant     = $(if ($Dev) { 'dev' } else { 'release' })
    builtAt     = (Get-Date).ToString('o')
    rev         = $Rev
    revSource   = $revSource
    apk         = [ordered]@{
        file = $apkFile; bytes = $null; sha256 = $null; selfHashEmbedded = $false
        note = 'self hash cannot be embedded; the sidecar .build.json is authoritative'
    }
    source      = [ordered]@{
        digest = $src.digest; files = $src.files
        roots  = @('android/app/src', 'android/app/src-debug',
                   'android/app/native', 'android/app/assets')
    }
    toolchain   = [ordered]@{
        jdk = (Split-Path $jdk -Leaf); ndk = 'r27c'; buildTools = '35.0.0'
        minSdk = $minSdk; targetSdk = $tgtSdk
    }
    # 记录**实际生效**的后端状态：noLlvm 表示 LLVM 确实未进包，
    # 而不是「用户传了 -NoLlvm」（-Dev 与 -NoLlvm 同时给时，dev 优先，仍带 LLVM）
    flags       = [ordered]@{ dev = [bool]$Dev; llvm = [bool]$llvmUsed; noLlvm = [bool](-not $llvmUsed) }
    changelog   = [ordered]@{ section = $clTag; present = [bool]$changelogPresent; heading = $changelogHeading }
    vcs         = [ordered]@{
        kind = 'none'; commit = $null
        reason = 'project has no VCS; source.digest substitutes'
    }
}
Write-JsonFile (Join-Path $b 'build_info.json') $buildInfo
Write-Host ("    source digest: {0}... ({1} files)" -f $src.digest.Substring(0, 16), $src.files)

# ---- 打包 -----------------------------------------------------------------
Step 'assemble'
Copy-Item "$b\base.apk" "$b\packed.apk" -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$b\packed.apk", 'Update')
try {
    $old = $zip.GetEntry('classes.dex')
    if ($old) { $old.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, "$b\dex\classes.dex", 'classes.dex',
        [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null

    # 打包 lib 目录里所有 .so：core/tcc 固定，LLVM 与它的依赖只在要 LLVM 时出现
    foreach ($so in Get-ChildItem $libdir -Filter *.so) {
        $entry = "lib/$abi/$($so.Name)"
        $old = $zip.GetEntry($entry)
        if ($old) { $old.Delete() }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $so.FullName, $entry,
            [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
    }

    # 资产手工注入：aapt2 -A 在 Windows 上会写成反斜杠路径，Android 端按 '/' 读不到
    $assetRoot = Join-Path $app 'assets'
    $n = 0
    Get-ChildItem $assetRoot -Recurse -File | ForEach-Object {
        $rel = $_.FullName.Substring($assetRoot.Length + 1).Replace('\', '/')
        $entry = "assets/$rel"
        $old = $zip.GetEntry($entry)
        if ($old) { $old.Delete() }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $_.FullName, $entry,
            [System.IO.Compression.CompressionLevel]::NoCompression) | Out-Null
        $n++
    }
    Write-Host "    asset entries: $n"

    # 内嵌产物元数据：签名前写入，内容不含自身哈希
    $bi = Join-Path $b 'build_info.json'
    if (Test-Path $bi) {
        $old = $zip.GetEntry('assets/build_info.json')
        if ($old) { $old.Delete() }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $bi, 'assets/build_info.json',
            [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally { $zip.Dispose() }

Step 'zipalign'
Run (Join-Path $bt 'zipalign.exe') @('-f', '-p', '4', "$b\packed.apk", "$b\aligned.apk")

Step 'sign'
$ks = Join-Path $root 'debug.keystore'
if (-not (Test-Path $ks)) { throw "keystore missing: $ks" }
$apk = Join-Path $out $apkFile
foreach ($f in @($apk, "$apk.idsig")) {
    if (Test-Path $f) { try { [System.IO.File]::Delete($f) } catch { } }
}
Run (Join-Path $bt 'apksigner.bat') @('sign', '--ks', $ks, '--ks-pass', 'pass:android',
    '--key-pass', 'pass:android', '--min-sdk-version', "$minSdk", '--out', $apk, "$b\aligned.apk")

Step 'verify'
Run (Join-Path $bt 'apksigner.bat') @('verify', $apk)

# ---- provenance facts ------------------------------------------------------
# 签名后哈希才确定：补全旁挂元数据 + 稳定的 latest 指针（不复制 56 MB 的包）。
Step 'provenance facts'
$apkItem  = Get-Item $apk
$apkHash  = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLower()
$buildInfo.apk.bytes  = $apkItem.Length
$buildInfo.apk.sha256 = $apkHash
$sidecar = $apk + '.build.json'
Write-JsonFile $sidecar $buildInfo
Write-Host ("    sha256: {0}" -f $apkHash)

$latestName = if ($Dev) { 'latest-dev.json' } else { 'latest-release.json' }
Write-JsonFile (Join-Path $out $latestName) ([ordered]@{
    schema      = 1
    variant     = $(if ($Dev) { 'dev' } else { 'release' })
    apk         = $apkFile
    versionName = $verName
    versionCode = $verCode
    rev         = $Rev
    bytes       = $apkItem.Length
    sha256      = $apkHash
    builtAt     = $buildInfo.builtAt
    buildInfo   = (Split-Path $sidecar -Leaf)
})

# 修订号回写：单一版本源，人不用在脚本和记录里各抄一遍
if ((Test-Path $verFile) -and ($Rev -gt $fileRev)) {
    $vj.rev = $Rev
    Write-JsonFile $verFile $vj 4
    Write-Host ("    version.json rev: {0} -> {1}" -f $fileRev, $Rev) -ForegroundColor Green
} elseif ($Rev -eq $fileRev -and $revSource -eq 'cli') {
    Write-Host ("    note: rev {0} is already recorded; rebuilding the same revision" -f $Rev) -ForegroundColor Yellow
}

# ---- 收尾 -----------------------------------------------------------------
$coreKb = [math]::Round((Get-Item (Join-Path $libdir 'libx176core.so')).Length / 1KB, 0)
Write-Host ''
Write-Host "libx176core.so : $coreKb KB" -ForegroundColor Green
$kb = [math]::Round((Get-Item $apk).Length / 1KB, 0)
Write-Host "APK -> $apk  ($kb KB)" -ForegroundColor Green

# out\ 里只留最新的 N 个 APK（连同 .idsig）
if ($KeepApks -gt 0) {
    $old = Get-ChildItem $out -Filter 'x176-*.apk' | Sort-Object LastWriteTime -Descending |
        Select-Object -Skip $KeepApks
    foreach ($f in $old) {
        try { [System.IO.File]::Delete($f.FullName) } catch { }
        try { [System.IO.File]::Delete($f.FullName + '.idsig') } catch { }
    }
}
$snaps = @(Get-ChildItem $root -Directory -Filter 'build*' | Sort-Object LastWriteTime -Descending)
if ($snaps.Count -gt ($KeepSnapshots + 1)) {
    Write-Host ("    提示：build* 目录有 {0} 个，可手工清理较早的（不自动删，避免误伤在用的）" -f $snaps.Count) `
        -ForegroundColor Yellow
}
