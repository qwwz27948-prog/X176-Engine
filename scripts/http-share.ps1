# 轻量本地文件分享服务器（TcpListener 手搓，零依赖）
# 用法: powershell -File http-share.ps1 -Root <目录> -Port 8389
#   GET /            文件列表
#   GET /<文件名>    标准 HTTP（含头，支持单段 Range）
#   GET /raw/<文件名> 裸流：只输出文件内容，无任何 HTTP 头（供 nc 直接落地）
param(
    [string]$Root = 'C:\x176\android\out',
    [int]$Port = 8389
)
$ErrorActionPreference = 'Stop'
$listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Any, $Port)
$listener.Start()
Write-Output "LISTENING 0.0.0.0:$Port root=$Root"

function Send-Head($net, $code, $ctype, $len, $extra) {
    $hdr = "HTTP/1.1 $code`r`nContent-Type: $ctype`r`nContent-Length: $len`r`nAccept-Ranges: bytes`r`nConnection: close`r`n"
    if ($extra) { $hdr += $extra }
    $hdr += "`r`n"
    $b = [Text.Encoding]::ASCII.GetBytes($hdr)
    $net.Write($b, 0, $b.Length)
}

while ($true) {
    $cli = $listener.AcceptTcpClient()
    try {
        $cli.NoDelay = $true
        $net = $cli.GetStream()
        $net.ReadTimeout = 15000
        $rd = New-Object System.IO.StreamReader($net)
        $reqLine = $rd.ReadLine()
        if (-not $reqLine) { $cli.Close(); continue }
        $parts = $reqLine -split ' '
        $method = $parts[0]
        $path = [Uri]::UnescapeDataString(($parts[1] -split '\?')[0])
        $range = $null
        while ($true) {
            $l = $rd.ReadLine()
            if ($l -eq '') { break }
            if ($l -match '(?i)^Range:\s*bytes=(\d+)-(\d*)$') {
                $range = @([long]$Matches[1], [long]$Matches[2])
            }
        }
        $leaf = $path.Trim('/')
        $isRaw = $false
        if ($leaf -like 'raw/*') { $isRaw = $true; $leaf = $leaf.Substring(4) }

        if ($leaf -eq '' -or $leaf -eq 'index.html') {
            $files = Get-ChildItem $Root -File | Sort-Object LastWriteTime -Descending
            $sb = New-Object Text.StringBuilder
            [void]$sb.Append('<html><meta charset="utf-8"><body><h3>' + (Split-Path $Root -Leaf) + '</h3><ul>')
            foreach ($f in $files) {
                [void]$sb.Append('<li><a href="/' + $f.Name + '">' + $f.Name + '</a> ' + [math]::Round($f.Length / 1MB, 2) + ' MB</li>')
            }
            [void]$sb.Append('</ul></body></html>')
            $bytes = [Text.Encoding]::UTF8.GetBytes($sb.ToString())
            Send-Head $net '200 OK' 'text/html; charset=utf-8' $bytes.Length $null
            $net.Write($bytes, 0, $bytes.Length)
        } else {
            $full = Join-Path $Root $leaf
            $fi = Get-Item $full -ErrorAction SilentlyContinue
            if (-not $fi -or -not $fi.Length) {
                $bytes = [Text.Encoding]::UTF8.GetBytes('404')
                Send-Head $net '404 Not Found' 'text/plain' $bytes.Length $null
                $net.Write($bytes, 0, $bytes.Length)
            } else {
                $size = $fi.Length
                $start = 0; $len = $size
                if (-not $isRaw) {
                    $code = '200 OK'
                    if ($range) {
                        $start = $range[0]
                        if ($range[1] -gt 0 -and $range[1] -lt $size) { $len = $range[1] - $start + 1 } else { $len = $size - $start }
                        $code = '206 Partial Content'
                    }
                    $ctype = 'application/octet-stream'
                    if ($fi.Name -like '*.apk') { $ctype = 'application/vnd.android.package-archive' }
                    $extra = $null
                    if ($code -like '206*') { $extra = "Content-Range: bytes $start-$($start + $len - 1)/$size`r`n" }
                    Send-Head $net $code $ctype $len $extra
                }
                if ($method -ne 'HEAD') {
                    $fs = [IO.File]::OpenRead($full)
                    if ($start -gt 0) { [void]$fs.Seek($start, 'Begin') }
                    $buf = New-Object byte[] 1048576
                    $left = $len
                    $sw = [Diagnostics.Stopwatch]::StartNew()
                    while ($left -gt 0) {
                        $n = $fs.Read($buf, 0, [int][Math]::Min($buf.Length, $left))
                        if ($n -le 0) { break }
                        $net.Write($buf, 0, $n)
                        $left -= $n
                    }
                    $net.Flush()
                    $sw.Stop()
                    Write-Output ("SERVE {0} {1} raw={2} {3:N2}MB {4:N1}s {5:N2}MB/s from {6}" -f `
                        $method, $fi.Name, $isRaw, ($len / 1MB), $sw.Elapsed.TotalSeconds, `
                        (($len / 1MB) / [Math]::Max($sw.Elapsed.TotalSeconds, 0.001)), $cli.Client.RemoteEndPoint)
                    $fs.Close()
                }
            }
        }
    } catch {
        Write-Output ("ERR " + $_.Exception.Message)
    } finally {
        try { $cli.Close() } catch {}
    }
}
