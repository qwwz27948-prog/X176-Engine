# 一次性把 MainActivity 里所有 setDuration(数字) 收口到 d(...)（d = Motion.duration）
$p = Join-Path $PSScriptRoot 'app\src\com\x176\engine\MainActivity.java'
$t = [IO.File]::ReadAllText($p, [Text.Encoding]::UTF8)

# 已经用 Tokens 的两种
$t = $t.Replace('.setDuration(Tokens.pressMs(this))', '.setDuration(d(Tokens.pressMs(this)))')
$t = $t.Replace('.setDuration(Tokens.releaseMs(this))', '.setDuration(d(Tokens.releaseMs(this)))')

# 纯数字
$t = [regex]::Replace($t, '\.setDuration\((\d+)\)', '.setDuration(d($1))')

[IO.File]::WriteAllText($p, $t, (New-Object Text.UTF8Encoding($false)))
Write-Host 'main activity durations wrapped'
