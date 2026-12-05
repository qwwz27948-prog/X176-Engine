# ============================================================================
# contrast.ps1 - WCAG 对比度审计
#   正文 text  >= 4.5
#   次要/提示  >= 3.0
#   背景：x_screen（取主题 bg / bg_deep 中较差者）、x_card（surface / surface_2）
#   输出 contrast.csv，退出码 0 = 全部达标
# ============================================================================
$ErrorActionPreference = 'Stop'

$tokens = Join-Path $PSScriptRoot 'app\res\values\x_tokens.xml'
$csv    = Join-Path $PSScriptRoot 'contrast.csv'

[xml]$doc = Get-Content $tokens -Raw -Encoding UTF8
$colors = @{}
foreach ($c in $doc.resources.color) {
    $colors[$c.name] = [string]$c.'#text'
}

function Get-Rgb([string]$hex) {
    $h = $hex.TrimStart('#')
    if ($h.Length -eq 8) { $h = $h.Substring(2) }   # 去掉 AA
    if ($h.Length -ne 6) { return $null }
    return @(
        [Convert]::ToInt32($h.Substring(0, 2), 16),
        [Convert]::ToInt32($h.Substring(2, 2), 16),
        [Convert]::ToInt32($h.Substring(4, 2), 16))
}

function Get-Lum($rgb) {
    $c = @()
    foreach ($v in $rgb) {
        $s = $v / 255.0
        if ($s -le 0.03928) { $c += ($s / 12.92) } else { $c += [Math]::Pow((($s + 0.055) / 1.055), 2.4) }
    }
    return 0.2126 * $c[0] + 0.7152 * $c[1] + 0.0722 * $c[2]
}

function Get-Ratio($fg, $bg) {
    $l1 = Get-Lum (Get-Rgb $fg)
    $l2 = Get-Lum (Get-Rgb $bg)
    if ($l1 -lt $l2) { $t = $l1; $l1 = $l2; $l2 = $t }
    return ($l1 + 0.05) / ($l2 + 0.05)
}

$checks = @(
    @{ Theme = 'night'; Text = 'b_text';   Role = 'body';  Need = 4.5 },
    @{ Theme = 'night'; Text = 'b_text_2'; Role = 'minor'; Need = 3.0 },
    @{ Theme = 'night'; Text = 'b_text_3'; Role = 'hint';  Need = 3.0 },
    @{ Theme = 'twilight'; Text = 'c_text';   Role = 'body';  Need = 4.5 },
    @{ Theme = 'twilight'; Text = 'c_text_2'; Role = 'minor'; Need = 3.0 },
    @{ Theme = 'twilight'; Text = 'c_text_3'; Role = 'hint';  Need = 3.0 },
    @{ Theme = 'mist'; Text = 'm_text';   Role = 'body';  Need = 4.5 },
    @{ Theme = 'mist'; Text = 'm_text_2'; Role = 'minor'; Need = 3.0 },
    @{ Theme = 'mist'; Text = 'm_text_3'; Role = 'hint';  Need = 3.0 }
)

$bgs = @(
    @{ Theme = 'night'; Bg = 'b_bg';      Surface = 'x_screen' },
    @{ Theme = 'night'; Bg = 'b_bg_deep'; Surface = 'x_screen' },
    @{ Theme = 'night'; Bg = 'b_surface'; Surface = 'x_card' },
    @{ Theme = 'night'; Bg = 'b_surface_2'; Surface = 'x_card' },
    @{ Theme = 'twilight'; Bg = 'c_bg';      Surface = 'x_screen' },
    @{ Theme = 'twilight'; Bg = 'c_bg_deep'; Surface = 'x_screen' },
    @{ Theme = 'twilight'; Bg = 'c_surface'; Surface = 'x_card' },
    @{ Theme = 'twilight'; Bg = 'c_surface_2'; Surface = 'x_card' },
    @{ Theme = 'mist'; Bg = 'm_bg';        Surface = 'x_screen' },
    @{ Theme = 'mist'; Bg = 'm_bg_deep';   Surface = 'x_screen' },
    @{ Theme = 'mist'; Bg = 'm_surface';   Surface = 'x_card' },
    @{ Theme = 'mist'; Bg = 'm_surface_2'; Surface = 'x_card' }
)

$rows = New-Object System.Collections.Generic.List[string]
$fail = 0

foreach ($chk in $checks) {
    foreach ($bg in ($bgs | Where-Object { $_.Theme -eq $chk.Theme })) {
        if (-not $colors.ContainsKey($chk.Text) -or -not $colors.ContainsKey($bg.Bg)) { continue }
        $r = Get-Ratio $colors[$chk.Text] $colors[$bg.Bg]
        $ok = $r -ge $chk.Need
        if (-not $ok) { $fail++ }
        $rows.Add(("{0},{1},{2},{3},{4},{5:N2},{6:N2},{7}" -f
            $chk.Theme, $chk.Text, $chk.Role, $bg.Surface, $bg.Bg, $r, $chk.Need,
            $(if ($ok) { 'PASS' } else { 'FAIL' })))
    }
}

"theme,text_token,role,surface,against_color,ratio,required,result" | Set-Content -Path $csv -Encoding UTF8
$rows | Add-Content -Path $csv -Encoding UTF8

Write-Host ("checked rows: {0}" -f $rows.Count)
Write-Host ("failures    : {0}" -f $fail)
$rows | Where-Object { $_ -like '*FAIL' } | ForEach-Object { Write-Host ("  " + $_) }
Write-Host ("csv         : " + $csv)

if ($fail -gt 0) { exit 1 } else { exit 0 }
