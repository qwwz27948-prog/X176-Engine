# 生成 5 档密度的兜底 PNG（adaptive icon 只在 API 26+ 生效）
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$root = Join-Path $PSScriptRoot 'app\res'
$sizes = @{ 'mipmap-mdpi' = 48; 'mipmap-hdpi' = 72; 'mipmap-xhdpi' = 96; 'mipmap-xxhdpi' = 144; 'mipmap-xxxhdpi' = 192 }

function New-Icon([int]$s, [bool]$round) {
    $bmp = New-Object System.Drawing.Bitmap($s, $s)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = 'AntiAlias'
    $g.Clear([System.Drawing.Color]::Transparent)

    $rect = New-Object System.Drawing.Rectangle(0, 0, $s, $s)
    $c1 = [System.Drawing.Color]::FromArgb(255, 139, 92, 246)
    $c2 = [System.Drawing.Color]::FromArgb(255, 12, 9, 20)
    $brush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, $c1, $c2, 45.0)

    if ($round) {
        $g.FillEllipse($brush, 0, 0, $s - 1, $s - 1)
    } else {
        $r = [int]($s * 0.22)
        $path = New-Object System.Drawing.Drawing2D.GraphicsPath
        $d = $r * 2
        $path.AddArc(0, 0, $d, $d, 180, 90)
        $path.AddArc($s - $d, 0, $d, $d, 270, 90)
        $path.AddArc($s - $d, $s - $d, $d, $d, 0, 90)
        $path.AddArc(0, $s - $d, $d, $d, 90, 90)
        $path.CloseFigure()
        $g.FillPath($brush, $path)
    }

    # 波形
    $pen = New-Object System.Drawing.Pen([System.Drawing.Color]::White, [single]($s * 0.055))
    $pen.StartCap = 'Round'; $pen.EndCap = 'Round'; $pen.LineJoin = 'Round'
    $pts = @(
        (New-Object System.Drawing.PointF([single]($s * 0.18), [single]($s * 0.57))),
        (New-Object System.Drawing.PointF([single]($s * 0.30), [single]($s * 0.57))),
        (New-Object System.Drawing.PointF([single]($s * 0.35), [single]($s * 0.42))),
        (New-Object System.Drawing.PointF([single]($s * 0.43), [single]($s * 0.74))),
        (New-Object System.Drawing.PointF([single]($s * 0.50), [single]($s * 0.50))),
        (New-Object System.Drawing.PointF([single]($s * 0.56), [single]($s * 0.57))),
        (New-Object System.Drawing.PointF([single]($s * 0.67), [single]($s * 0.57)))
    )
    $g.DrawLines($pen, $pts)

    # 闪电
    $gold = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 245, 200, 107))
    $bolt = @(
        (New-Object System.Drawing.PointF([single]($s * 0.65), [single]($s * 0.22))),
        (New-Object System.Drawing.PointF([single]($s * 0.52), [single]($s * 0.47))),
        (New-Object System.Drawing.PointF([single]($s * 0.61), [single]($s * 0.47))),
        (New-Object System.Drawing.PointF([single]($s * 0.56), [single]($s * 0.65))),
        (New-Object System.Drawing.PointF([single]($s * 0.73), [single]($s * 0.39))),
        (New-Object System.Drawing.PointF([single]($s * 0.63), [single]($s * 0.39)))
    )
    $g.FillPolygon($gold, $bolt)

    return $bmp
}

foreach ($k in $sizes.Keys) {
    $dir = Join-Path $root $k
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $s = $sizes[$k]
    $b1 = New-Icon $s $false
    $b1.Save((Join-Path $dir 'ic_launcher.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $b2 = New-Icon $s $true
    $b2.Save((Join-Path $dir 'ic_launcher_round.png'), [System.Drawing.Imaging.ImageFormat]::Png)
    $b1.Dispose(); $b2.Dispose()
    Write-Host ("{0} -> {1}px" -f $k, $s)
}
Write-Host 'icons done'
