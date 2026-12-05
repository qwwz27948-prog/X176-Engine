# ============================================================================
# scan_new.ps1 - scan heap allocations (new) inside render-hot methods
#   targets: EqView.onDraw / EqView.onSizeChanged / MainActivity.onDraw
#   exit 0 when onDraw has zero allocations
# ============================================================================
$ErrorActionPreference = 'Stop'

$targets = @(
    @{ File = (Join-Path $PSScriptRoot 'app\src\com\x176\engine\EqView.java');        Methods = @('onDraw', 'onSizeChanged') },
    @{ File = (Join-Path $PSScriptRoot 'app\src\com\x176\engine\MainActivity.java'); Methods = @('onDraw', 'onSizeChanged') },
    @{ File = (Join-Path $PSScriptRoot 'app\src\com\x176\engine\ChainView.java'); Methods = @('onDraw') },
    @{ File = (Join-Path $PSScriptRoot 'app\src\com\x176\engine\AxisView.java'); Methods = @('onDraw') }
)

$total = 0
$blocking = 0

foreach ($t in $targets) {
    if (-not (Test-Path $t.File)) { Write-Host ("MISSING " + $t.File); continue }
    $name  = Split-Path $t.File -Leaf
    $lines = [IO.File]::ReadAllLines($t.File)

    foreach ($m in $t.Methods) {
        $start = -1
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match ("void\s+" + $m + "\s*\(")) { $start = $i; break }
        }
        if ($start -lt 0) {
            Write-Host ("{0,-16} {1,-14} NOT FOUND (skipped)" -f $name, $m)
            continue
        }

        $depth = 0
        $end = $start
        $opened = $false
        for ($i = $start; $i -lt $lines.Count; $i++) {
            $l = $lines[$i]
            $open  = ([regex]::Matches($l, '\{')).Count
            $close = ([regex]::Matches($l, '\}')).Count
            if ($open -gt 0) { $opened = $true }
            $depth += ($open - $close)
            if ($opened -and $depth -le 0) { $end = $i; break }
        }

        $hits = 0
        for ($i = $start; $i -le $end; $i++) {
            $c = ([regex]::Matches($lines[$i], '(?<![\w\.])new\s+[A-Za-z_]')).Count
            if ($c -gt 0) {
                Write-Host ("    L{0}: {1}" -f ($i + 1), $lines[$i].Trim())
                $hits += $c
            }
        }
        Write-Host ("{0,-16} {1,-14} lines {2}-{3}  new={4}" -f $name, $m, ($start + 1), ($end + 1), $hits)
        $total += $hits
        if ($m -eq 'onDraw') { $blocking += $hits }
    }
}

Write-Host ("TOTAL new in scanned methods = " + $total)
Write-Host ("BLOCKING (onDraw) = " + $blocking)
if ($blocking -gt 0) { exit 1 } else { exit 0 }
