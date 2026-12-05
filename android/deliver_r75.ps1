param(
    [string]$Device = '100.111.220.17',
    [int]$Port = 42243,
    [string]$Apk = 'C:\x176\android\out\x176-x1.0.00r75.apk',
    [switch]$SkipCleanup
)

$ErrorActionPreference = 'Stop'
$adb = 'C:\Users\Administrator\android-sdk\platform-tools\adb.exe'
$serial = "$Device`:$Port"
$outDir = 'C:\x176\android\out\shots'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Say($m) { Write-Host "==> $m" -ForegroundColor Cyan }
function Sh($cmd) {
    $r = & $adb -s $serial shell $cmd 2>&1
    if ($LASTEXITCODE -ne 0) { throw "adb shell failed: $cmd`n$r" }
    return ($r -join "`n")
}
function FreeKb($path) {
    $df = Sh "df -k $path"
    $line = ($df -split "`n" | Where-Object { $_ -match '\s/\S+$' } | Select-Object -Last 1)
    if (-not $line) { return 0 }
    $cols = $line -split '\s+'
    return [int64]$cols[3]
}
function Shot([string]$path) {
    Sh "screencap -p /sdcard/x176_shot.png" | Out-Null
    & $adb -s $serial pull /sdcard/x176_shot.png $path 2>&1 | Out-Null
    Sh "rm -f /sdcard/x176_shot.png" | Out-Null
}
function TapText([string]$needle, [int]$maxSwipe = 4) {
    for ($k = 0; $k -le $maxSwipe; $k++) {
        Sh "uiautomator dump /sdcard/x176_ui.xml" | Out-Null
        & $adb -s $serial pull /sdcard/x176_ui.xml "$outDir\ui.xml" 2>&1 | Out-Null
        try {
            [xml]$x = Get-Content "$outDir\ui.xml" -Encoding UTF8
            $n = $x.SelectNodes('//node') | Where-Object { $_.text -and $_.text.Contains($needle) } | Select-Object -First 1
            if ($n) {
                $m = [regex]::Match($n.bounds, '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')
                if ($m.Success) {
                    $cx = ([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2
                    $cy = ([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2
                    Sh "input tap $([int]$cx) $([int]$cy)" | Out-Null
                    return $true
                }
            }
        } catch {}
        Sh "input swipe 540 1900 540 900 260" | Out-Null
        Start-Sleep -Milliseconds 450
    }
    return $false
}

Say "connect $serial"
& $adb connect $serial | Out-Host
$dev = (& $adb devices) -join "`n"
if ($dev -notmatch [regex]::Escape($serial) + '\s+device') {
    throw "设备未上线：$serial（请打开手机 USB 调试 / Tailscale，并提供新端口）"
}
if (-not (Test-Path $Apk)) { throw "APK 不存在：$Apk" }

$apkBytes = (Get-Item $Apk).Length
Say ('APK: {0}  {1:N0} bytes' -f $Apk, $apkBytes)
Say '安装前存储'
Sh "df -h /data /sdcard" | Out-Host
Sh "ls -lh /sdcard/Download 2>/dev/null | grep -i x176" | Out-Host

if (-not $SkipCleanup) {
    Say '强制清理无风险 / 低风险非必要内容'
    # 旧 X176 安装包与临时包：可重新生成，不涉及用户数据
    Sh "rm -f /sdcard/Download/x176-*.apk /sdcard/Download/x176-*.apk.idsig" | Out-Null
    Sh "rm -f /data/local/tmp/x176-*.apk /data/local/tmp/x176-*.idsig /data/local/tmp/*.log" | Out-Null
    # 日志 / 临时文件
    Sh "rm -f /sdcard/Download/*.log /sdcard/Download/*.tmp" | Out-Null
    # 系统级缓存裁剪（只删 cache，不动应用数据与下载的用户文件）
    Sh "pm trim-caches 1073741824" | Out-Null
    Sh "sync" | Out-Null
}

Say '清理后存储'
Sh "df -h /data /sdcard" | Out-Host
$freeKb = FreeKb '/data'
Say ('/data 可用：{0:N0} MB' -f ($freeKb / 1024))
if ($freeKb -lt 262144) { throw '可用空间低于 256 MB，停止安装' }

Say '安装（保留数据覆盖升级）'
& $adb -s $serial install -r -d $Apk | Out-Host
if ($LASTEXITCODE -ne 0) { throw '安装失败' }

Say '版本校验'
$ver = Sh "dumpsys package com.x176.engine | grep -E 'versionName|versionCode|codePath'"
$ver | Out-Host
if ($ver -notmatch '1\.0\.00r75') { throw '安装后的 versionName 不是 1.0.00r75' }

Say '启动主界面'
Sh "am force-stop com.x176.engine" | Out-Null
Sh "am start -W -n com.x176.engine/.MainActivity" | Out-Host
Start-Sleep -Seconds 3
Shot "$outDir\r75_home.png"

Say '进入调参页'
$okTune = TapText '可视化调参' 3
if (-not $okTune) { $okTune = TapText '调参' 2 }
if (-not $okTune) { throw '未找到「可视化调参」入口' }
Start-Sleep -Seconds 2
Shot "$outDir\r75_tune.png"

Say '打开深度调参台'
$okLab = TapText '深度调参台' 5
if (-not $okLab) { throw '未找到「深度调参台 v4 · oil5 预演」按钮' }
Start-Sleep -Seconds 4
$act = Sh "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'"
$act | Out-Host
if ($act -notmatch 'TuneLabActivity') { throw '深度调参台未进入前台' }
Shot "$outDir\r75_tune_lab.png"

Say '返回与崩溃检查'
Sh "input keyevent 4" | Out-Null
Start-Sleep -Milliseconds 800
$crash = Sh "logcat -d -t 600 | grep -E 'FATAL EXCEPTION|AndroidRuntime.*FATAL|chromium.*FATAL'"
if ($crash) { $crash | Out-Host } else { Say '无 FATAL 日志' }

Say '安装后存储'
Sh "df -h /data /sdcard" | Out-Host
$freeKb2 = FreeKb '/data'
Say ('/data 可用：{0:N0} MB' -f ($freeKb2 / 1024))

Say 'DONE · 截图在 out\shots · 最终 APK'
Get-Item $Apk | Select-Object FullName, Length, LastWriteTime | Format-Table -AutoSize

