# ============================================================================
# grid_check.ps1 - 4dp 网格检查
#   扫描 activity_main.xml / activity_settings.xml 的 padding/margin 字面量，
#   非 4 的倍数且不在白名单（1dp 描边 / 21dp 既有基线）→ 记为违规。
#   输出 grid_check.csv；退出码 0 = 通过。
#   加 -Fix 参数则就地把违规值四舍五入到最近的 4 倍数（1/21 不动）。
# ============================================================================
param([switch]$Fix)

$ErrorActionPreference = 'Stop'

$files = @(
    (Join-Path $PSScriptRoot 'app\res\layout\activity_main.xml'),
    (Join-Path $PSScriptRoot 'app\res\layout\activity_settings.xml')
)
$csv = Join-Path $PSScriptRoot 'grid_check.csv'
$white = @(1, 21)          # 描边 / 既有基线
$attrRe = 'android:(layout_)?(padding|margin)(Start|Top|End|Bottom|Left|Right)?="(\d+)dp"'

$rows = New-Object System.Collections.Generic.List[string]
$fixed = 0

foreach ($f in $files) {
    $name = Split-Path $f -Leaf
    $text = [IO.File]::ReadAllText($f, [Text.Encoding]::UTF8)

    foreach ($m in [regex]::Matches($text, $attrRe)) {
        $v = [int]$m.Groups[4].Value
        if ($white -contains $v) { continue }
        if ($v % 4 -eq 0) { continue }

        $line = ($text.Substring(0, $m.Index) -split "`n").Count
        $rounded = [int]([Math]::Round($v / 4.0, [MidpointRounding]::AwayFromZero) * 4)
        if ($rounded -lt 4) { $rounded = 4 }
        $rows.Add(("{0},{1},{2},{3}dp,{4}dp" -f $name, $line, $m.Groups[0].Value.Split('=')[0], $v, $rounded))

        if ($Fix) {
            $repl = $m.Value.Replace("`"$($v)dp`"", "`"$($rounded)dp`"")
            $text = $text.Replace($m.Value, $repl)
            $fixed++
        }
    }

    if ($Fix -and $fixed -gt 0) {
        [IO.File]::WriteAllText($f, $text, (New-Object Text.UTF8Encoding($false)))
    }
}

"file,line,attribute,value,suggested" | Set-Content -Path $csv -Encoding UTF8
if ($rows.Count -gt 0) { $rows | Add-Content -Path $csv -Encoding UTF8 }

Write-Host ("checked    : activity_main.xml + activity_settings.xml")
Write-Host ("violations : {0}" -f $rows.Count)
if ($Fix) { Write-Host ("fixed      : {0}" -f $fixed) }
$rows | Select-Object -First 20 | ForEach-Object { Write-Host ("  " + $_) }
Write-Host ("csv        : " + $csv)

if ($rows.Count -gt 0 -and -not $Fix) { exit 1 } else { exit 0 }
