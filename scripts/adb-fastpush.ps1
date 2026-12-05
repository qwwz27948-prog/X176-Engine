param(
    [string]$File = 'C:\x176\android\out\x176-dev-x1.0.00r123.apk',
    [string]$Serial = '100.111.220.17:34065',
    [string]$RemoteDir = '/sdcard/Download',
    [int]$Parts = 6
)
$ErrorActionPreference = 'Stop'
$adb = 'C:\Users\Administrator\android-sdk\platform-tools\adb.exe'
$tmp = Join-Path $env:TEMP ('fastpush_' + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Force -Path $tmp | Out-Null

$fi = Get-Item $File
$size = $fi.Length
$chunk = [math]::Ceiling($size / $Parts)

Write-Output ("SPLIT size={0} parts={1} chunk={2}" -f $size, $Parts, $chunk)

# 1. split locally
$fs = [IO.File]::OpenRead($File)
$names = @()
try {
    $buf = New-Object byte[] 1048576
    for ($i = 0; $i -lt $Parts; $i++) {
        $start = $i * $chunk
        if ($start -ge $size) { break }
        $len = [math]::Min($chunk, $size - $start)
        $outName = "part$i.bin"
        $names += $outName
        [void]$fs.Seek($start, 'Begin')
        $os = [IO.File]::Create((Join-Path $tmp $outName))
        $left = $len
        while ($left -gt 0) {
            $n = $fs.Read($buf, 0, [int][math]::Min($buf.Length, $left))
            if ($n -le 0) { break }
            $os.Write($buf, 0, $n)
            $left -= $n
        }
        $os.Close()
    }
} finally { $fs.Close() }

# 2. parallel push
$sw = [Diagnostics.Stopwatch]::StartNew()
$procs = @()
foreach ($n in $names) {
    $pa = @('-s', $Serial, 'push', (Join-Path $tmp $n), "$RemoteDir/$n")
    $procs += Start-Process $adb -ArgumentList $pa -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $tmp "$n.out") -RedirectStandardError (Join-Path $tmp "$n.err")
}
Write-Output ("PUSHING {0} streams..." -f $procs.Count)
$procs | ForEach-Object { $_.WaitForExit() }
$sw.Stop()

$fail = 0
for ($i = 0; $i -lt $names.Count; $i++) {
    $code = $procs[$i].ExitCode
    if ($code -ne 0) {
        $fail++
        Write-Output ("FAIL {0} exit={1} err={2}" -f $names[$i], $code, ((Get-Content (Join-Path $tmp "$($names[$i]).err") -Raw -ErrorAction SilentlyContinue) -replace "`r|`n", ' '))
    }
}
$sec = [math]::Round($sw.Elapsed.TotalSeconds, 1)
Write-Output ("PUSH DONE in {0}s  avg={1} MB/s  failed={2}" -f $sec, [math]::Round(($size / 1MB) / [math]::Max($sec, 0.01), 2), $fail)

if ($fail -gt 0) { Write-Output 'ABORT: some parts failed'; exit 1 }

# 3. concatenate on device
$catList = ($names | ForEach-Object { "$RemoteDir/$_" }) -join ' '
$remote = "$RemoteDir/" + $fi.Name
$cmd = "cd $RemoteDir && cat $($names -join ' ') > tmp_join.apk && mv -f tmp_join.apk '" + $fi.Name + "' && rm -f $catList && stat -c %s '" + $fi.Name + "'"
Write-Output "JOIN: $cmd"
$out = & $adb -s $Serial shell $cmd 2>&1
Write-Output ("JOIN_RESULT={0}" -f ($out -join ' '))

# 4. verify md5
$localMd5 = (Get-FileHash $File -Algorithm MD5).Hash.ToLower()
$remoteMd5 = (& $adb -s $Serial shell "md5sum '$remote'" 2>&1) -join ' '
Write-Output ("MD5_LOCAL={0}" -f $localMd5)
Write-Output ("MD5_REMOTE={0}" -f ($remoteMd5 -replace '\s+', ' '))

Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
if ($remoteMd5 -match $localMd5) { Write-Output 'VERIFY_OK' } else { Write-Output 'VERIFY_FAIL'; exit 2 }
