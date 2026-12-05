param(
    [string]$File = 'C:\x176\android\out\x176-dev-x1.0.00r123.apk.gz',
    [string]$Serial = '100.111.220.17:40217',
    [string]$RemoteDir = '/sdcard/Download',
    [string]$RemoteName = 'r123.apk.gz',
    [int]$ChunkSize = 3145728,
    [int]$MaxRetry = 4
)
$ErrorActionPreference = 'Continue'
$adb = 'C:\Users\Administrator\android-sdk\platform-tools\adb.exe'

function Get-LocalMd5([string]$p) { (Get-FileHash $p -Algorithm MD5).Hash.ToLower() }
function Get-RemoteMd5([string]$p) {
    $r = & $adb -s $Serial shell "md5sum '$p' 2>/dev/null" 2>$null
    $t = ($r -join ' ').Trim()
    if ($t -match '^([0-9a-f]{32})') { return $Matches[1] }
    return ''
}
function Get-RemoteSize([string]$p) {
    $r = & $adb -s $Serial shell "stat -c %s '$p' 2>/dev/null" 2>$null
    $t = ($r -join '').Trim()
    if ($t -match '^\d+$') { return [int64]$t }
    return -1
}

$fi = Get-Item $File
if (-not $fi) { Write-Output "MISSING $File"; exit 1 }
$localGzMd5 = Get-LocalMd5 $File
Write-Output ("SOURCE {0} {1} bytes md5={2}" -f $fi.Name, $fi.Length, $localGzMd5)

# 确认设备在线
$dev = (& $adb devices) -join "`n"
if ($dev -notmatch [regex]::Escape($Serial) + '\s+device') {
    & $adb connect $Serial | Out-Null
    Start-Sleep -Seconds 2
    $dev = (& $adb devices) -join "`n"
    if ($dev -notmatch [regex]::Escape($Serial) + '\s+device') { Write-Output 'DEVICE_OFFLINE'; exit 2 }
}
Write-Output 'DEVICE_OK'

# 1. split locally
$tmp = Join-Path $env:TEMP ('chunk_' + $fi.Name)
if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$fs = [IO.File]::OpenRead($File)
$buf = New-Object byte[] 1048576
$chunks = @()
try {
    $idx = 0
    while ($true) {
        $name = ('x{0:D3}.bin' -f $idx)
        $os = [IO.File]::Create((Join-Path $tmp $name))
        $written = 0
        while ($written -lt $ChunkSize) {
            $n = $fs.Read($buf, 0, [int][math]::Min($buf.Length, $ChunkSize - $written))
            if ($n -le 0) { break }
            $os.Write($buf, 0, $n)
            $written += $n
        }
        $os.Close()
        if ($written -eq 0) { Remove-Item (Join-Path $tmp $name) -Force; break }
        $chunks += $name
        $idx++
        if ($written -lt $ChunkSize) { break }
    }
} finally { $fs.Close() }
Write-Output ("SPLIT into {0} chunks of {1} bytes" -f $chunks.Count, $ChunkSize)

# 2. per-chunk push + verify + retry
$total = $chunks.Count
$sw = [Diagnostics.Stopwatch]::StartNew()
for ($i = 0; $i -lt $total; $i++) {
    $name = $chunks[$i]
    $lp = Join-Path $tmp $name
    $lmd5 = Get-LocalMd5 $lp
    $rp = "$RemoteDir/$name"
    $ok = $false
    for ($try = 1; $try -le $MaxRetry; $try++) {
        $rmd5 = Get-RemoteMd5 $rp
        if ($rmd5 -eq $lmd5) { $ok = $true; Write-Output ("[{0}/{1}] {2} SKIP(already ok)" -f ($i + 1), $total, $name); break }
        & $adb -s $Serial push $lp $rp 2>&1 | Out-Null
        Start-Sleep -Milliseconds 300
        $rmd5 = Get-RemoteMd5 $rp
        if ($rmd5 -eq $lmd5) {
            $ok = $true
            Write-Output ("[{0}/{1}] {2} OK try={3}" -f ($i + 1), $total, $name, $try)
            break
        }
        Write-Output ("[{0}/{1}] {2} MISMATCH try={3} local={4} remote={5}" -f ($i + 1), $total, $name, $try, $lmd5.Substring(0, 8), ($(if ($rmd5) { $rmd5.Substring(0, 8) } else { 'none' })))
        Start-Sleep -Seconds 2
    }
    if (-not $ok) { Write-Output ("ABORT at {0} after {1} retries" -f $name, $MaxRetry); exit 3 }
}
$sw.Stop()
Write-Output ("PUSH_VERIFIED {0} chunks in {1}s" -f $total, [math]::Round($sw.Elapsed.TotalSeconds, 1))

# 3. join on device
$list = ($chunks | ForEach-Object { "$RemoteDir/$_" }) -join ' '
$joinCmd = "cd $RemoteDir && cat $($chunks -join ' ') > _join.gz && mv -f _join.gz '$RemoteName' && rm -f $($chunks -join ' ')"
& $adb -s $Serial shell $joinCmd 2>&1 | Out-Null
$rmd5 = Get-RemoteMd5 "$RemoteDir/$RemoteName"
$rsize = Get-RemoteSize "$RemoteDir/$RemoteName"
Write-Output ("JOINED size={0} md5={1}" -f $rsize, $rmd5)
if ($rmd5 -ne $localGzMd5) { Write-Output 'JOIN_VERIFY_FAIL'; exit 4 }
Write-Output 'JOIN_VERIFY_OK'

# 4. decompress on device and verify final apk
$apkName = $fi.Name -replace '\.gz$', ''
$gunzip = "cd $RemoteDir && rm -f '$apkName' && gzip -d -c '$RemoteName' > '$apkName' && stat -c %s '$apkName' && md5sum '$apkName'"
$out = (& $adb -s $Serial shell $gunzip) -join ' '
Write-Output ("GUNZIP_RESULT {0}" -f ($out -replace '\s+', ' '))
Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
Write-Output 'DONE'
