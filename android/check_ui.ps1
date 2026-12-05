# ============================================================================
# check_ui.ps1 —— UI 无障碍 / 命中区静态检查
#
# 扫描 activity_main.xml 与 activity_settings.xml：
#   1) 可点元素命中区 < 48dp
#   2) 可点元素缺 contentDescription
#
# 输出 check_ui.csv；要求结果 0 项。
# 退出码：0 = 通过；1 = 有问题
# ============================================================================
$ErrorActionPreference = 'Stop'
$NS = 'http://schemas.android.com/apk/res/android'

$root   = $PSScriptRoot
$layout = Join-Path $root 'app\res\layout'
$tokens = Join-Path $root 'app\res\values\x_tokens.xml'
$csv    = Join-Path $root 'check_ui.csv'
$minDp  = 48

# android: 命名空间属性
function A($el, $name) {
    $v = $el.GetAttribute($name, $NS)
    if ([string]::IsNullOrEmpty($v)) { $v = $el.GetAttribute($name) }
    return $v
}

# ---- 令牌：只收 dp ----
$dimens = @{}
[xml]$tok = Get-Content $tokens -Raw -Encoding UTF8
foreach ($n in $tok.resources.dimen) {
    $t = [string]$n.'#text'
    if ($t -match '^([\d\.]+)dp$') { $dimens[$n.name] = [double]$Matches[1] }
}

function Resolve-Dp([string]$v) {
    if ([string]::IsNullOrWhiteSpace($v)) { return $null }
    if ($v -match '^(-?[\d\.]+)dp$') { return [double]$Matches[1] }
    if ($v -match '^@dimen/(.+)$') {
        $k = $Matches[1]
        if ($dimens.ContainsKey($k)) { return $dimens[$k] }
    }
    return $null
}

$implicit = @('Button', 'ImageButton', 'Switch', 'CheckBox', 'RadioButton', 'SeekBar', 'EditText')
$rows = New-Object System.Collections.Generic.List[string]

foreach ($file in @('activity_main.xml', 'activity_settings.xml')) {
    [xml]$doc = Get-Content (Join-Path $layout $file) -Raw -Encoding UTF8

    foreach ($el in $doc.SelectNodes('//*')) {
        $tag = $el.LocalName
        if ($null -eq $tag) { continue }

        $clickable = (A $el 'clickable') -eq 'true'
        if (-not $clickable -and -not ($implicit -contains $tag)) { continue }

        $id = A $el 'id'
        if ($id) { $id = $id -replace '^@\+id/', '' } else { $id = "(no-id:$tag)" }

        $w    = A $el 'layout_width'
        $h    = A $el 'layout_height'
        $minH = A $el 'minHeight'
        $minW = A $el 'minWidth'

        $hDp = Resolve-Dp $h
        if ($null -eq $hDp) { $hDp = Resolve-Dp $minH }
        $wDp = Resolve-Dp $w
        if ($null -eq $wDp) { $wDp = Resolve-Dp $minW }
        # 0dp + layout_weight：宽度由权重决定，静态不可知，不判失败
        if ($w -eq '0dp' -and -not [string]::IsNullOrEmpty((A $el 'layout_weight'))) { $wDp = $null }

        $tooSmall = (($null -ne $hDp) -and ($hDp -lt $minDp)) -or
                    (($null -ne $wDp) -and ($wDp -lt $minDp))

        $desc = A $el 'contentDescription'
        $text = A $el 'text'
        $hasDesc = (-not [string]::IsNullOrWhiteSpace($desc)) -or
                   (-not [string]::IsNullOrWhiteSpace($text))

        if ($tooSmall) {
            $rows.Add("$file,$id,hit_size,height=$h minH=$minH width=$w minW=$minW")
        }
        if (-not $hasDesc) {
            $rows.Add("$file,$id,no_contentDescription,-")
        }
    }
}

"file,id,issue,detail" | Set-Content -Path $csv -Encoding UTF8
if ($rows.Count -gt 0) { $rows | Add-Content -Path $csv -Encoding UTF8 }

Write-Host "checked: activity_main.xml + activity_settings.xml"
Write-Host ("issues : {0}" -f $rows.Count)
foreach ($r in $rows) { Write-Host ("  " + $r) }
Write-Host ("csv    : " + $csv)

if ($rows.Count -gt 0) { exit 1 } else { exit 0 }
