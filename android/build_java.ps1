# ============================================================================
# M1c：Java 运行期转译器 -> C++ -> exe -> 对拍（一条命令）
#   这一步产出的 Eel2Cpp.class 就是将来打进 APK 的同一份代码
# 用法：powershell -ExecutionPolicy Bypass -File build_java.ps1
# ============================================================================
param(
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

$jdk  = __pick $Jdk 'jdk.dir' 'X176_JDK' 'C:\Program Files\JetBrains\PyCharm 2026.2.1\jbr'
$py   = __pick $Py 'python.exe' 'X176_PY' 'python'
$root = $PSScriptRoot
$src  = Join-Path $root 'app\src\com\x176\engine\eel\Eel2Cpp.java'
$cls  = Join-Path $root 'out\java_classes'
$gen  = Join-Path $root 'out\gen'
$m1   = Join-Path $root 'm1'
$proj = Join-Path (Split-Path $root -Parent) 'eel\X176_Freedom_1_8_41_WarmBody_Maintain.txt'

New-Item -ItemType Directory -Force -Path $cls, $gen | Out-Null

Write-Host '==> 1/4 javac (runtime transpiler)' -ForegroundColor Cyan
& "$jdk\bin\javac.exe" -encoding UTF-8 -d $cls $src
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Write-Host '==> 2/4 transpile EEL2 -> C++ (Java)' -ForegroundColor Cyan
& "$jdk\bin\java.exe" -cp $cls com.x176.engine.eel.Eel2Cpp $proj (Join-Path $gen 'x176_java.cpp')
if ($LASTEXITCODE -ne 0) { throw 'transpile failed' }

Write-Host '==> 3/4 compile (zig cc)' -ForegroundColor Cyan
& $py -m ziglang c++ -O2 -std=c++17 -ffp-contract=off -w `
    (Join-Path $gen 'x176_java.cpp') -o (Join-Path $m1 'out\gen\x176_java.exe')
if ($LASTEXITCODE -ne 0) { throw 'compile failed' }

Write-Host '==> 4/4 compare vs Python baseline' -ForegroundColor Cyan
Push-Location $m1
try {
    & $py cpprun.py --exe 'out\gen\x176_java.exe'
    exit $LASTEXITCODE
} finally { Pop-Location }
