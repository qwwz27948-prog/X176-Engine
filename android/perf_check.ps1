# ============================================================================
# perf_check.ps1 - 绘制热路径分配审计（第六个脚本）
#   扫描 app/src 下所有 .java：继承 View 且含 onDraw 的文件，
#   检查 onDraw 方法体内是否出现 new / String.format / getString / Log. / Collections.
#   输出 perf_check.csv；violations=0 时退出码 0。
# ============================================================================
$ErrorActionPreference = 'Stop'

$root = Join-Path $PSScriptRoot 'app\src'
$csv = Join-Path $PSScriptRoot 'perf_check.csv'
$patterns = @(
    @{ Kind = 'new'; Rx = '(?<![\w\.])new\s+[A-Za-z_]' },
    @{ Kind = 'String.format'; Rx = 'String\.format' },
    @{ Kind = 'getString'; Rx = '\bgetString\s*\(' },
    @{ Kind = 'Log'; Rx = '\bLog\.' },
    @{ Kind = 'Collections'; Rx = '\bCollections\.' }
)

$rows = New-Object System.Collections.Generic.List[string]

foreach ($f in (Get-ChildItem -Path $root -Recurse -Filter *.java)) {
    $text = [IO.File]::ReadAllText($f.FullName, [Text.Encoding]::UTF8)
    if ($text -notmatch 'extends\s+View\b') { continue }
    if ($text -notmatch 'void\s+onDraw\s*\(') { continue }

    # 去注释，避免注释里的 "new" 误报
    $clean = [regex]::Replace($text, '/\*.*?\*/', '', 'Singleline')
    $clean = [regex]::Replace($clean, '//[^\n]*', '')

    $idx = $clean.IndexOf('void onDraw(')
    $b = $clean.IndexOf('{', $idx)
    $depth = 0; $j = $b
    while ($j -lt $clean.Length) {
        $ch = $clean[$j]
        if ($ch -eq '{') { $depth++ }
        elseif ($ch -eq '}') { $depth--; if ($depth -eq 0) { break } }
        $j++
    }
    $body = $clean.Substring($b, $j - $b + 1)
    $bodyStartLine = ($clean.Substring(0, $b) -split "`n").Count

    foreach ($p in $patterns) {
        foreach ($m in [regex]::Matches($body, $p.Rx)) {
            $line = $bodyStartLine + (($body.Substring(0, $m.Index) -split "`n").Count - 1)
            $lineText = ($body -split "`n")[($body.Substring(0, $m.Index) -split "`n").Count - 1].Trim()
            $rows.Add(("{0},{1},{2},{3}" -f $f.Name, $line, $p.Kind, ($lineText -replace ',', ';')))
        }
    }
}

"file,line,kind,code" | Set-Content -Path $csv -Encoding UTF8
if ($rows.Count -gt 0) { $rows | Add-Content -Path $csv -Encoding UTF8 }

Write-Host ("scanned    : app/src/**/*.java (View + onDraw)")
Write-Host ("violations : {0}" -f $rows.Count)
$rows | Select-Object -First 15 | ForEach-Object { Write-Host ("  " + $_) }
Write-Host ("csv        : " + $csv)

if ($rows.Count -gt 0) { exit 1 } else { exit 0 }
