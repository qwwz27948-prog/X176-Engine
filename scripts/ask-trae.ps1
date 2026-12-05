# ============================================================================
# Hand a task to TRAE and supervise its reply.
#
#   .\ask-trae.ps1 -Status
#   .\ask-trae.ps1 -Message "question"            # IDE mode
#   .\ask-trae.ps1 -Message "question" -Solo      # SOLO mode
#
# Why this shape:
#   - TRAE streams its answer, so "text unchanged for N rounds" is the
#     completion signal (a fixed sleep is either too short or too wasteful)
#   - the reply lands in a file, so the caller can keep working in parallel
#   - NOTE: keep this file ASCII-only. PowerShell 5.1 reads .ps1 as ANSI and
#     mangles non-ASCII literals unless the file carries a BOM.
# ============================================================================
param(
    [string]$Message,
    [int]$WaitSec = 420,
    [int]$StableRounds = 3,
    [string]$Out = 'c:\x176\trae-reply.txt',
    [switch]$Solo,
    [switch]$Status
)

$ErrorActionPreference = 'Stop'
$trae = 'C:\Users\Administrator\CodeBuddy\Claw\trae.ps1'
if (-not (Test-Path $trae)) { throw "trae.ps1 not found: $trae" }

if ($Status -or -not $Message) {
    & $trae -Status
    if (-not $Message) { return }
}

$mode = if ($Solo) { 'solo' } else { 'ide' }
Write-Host "==> send to TRAE ($mode)"
& $trae -Mode $mode -Message $Message

Write-Host "==> supervising (max $WaitSec s, stop after $StableRounds stable rounds)"
$last = ''
$stable = 0
$rounds = [math]::Ceiling($WaitSec / 10.0)

for ($i = 1; $i -le $rounds; $i++) {
    Start-Sleep -Seconds 10
    $txt = ''
    try { $txt = (& $trae -Mode $mode -Read 2>&1 | Out-String) } catch { $txt = $last }
    if ($txt -eq $last) {
        $stable++
    } else {
        $stable = 0
        $last = $txt
    }
    Write-Host ("    [{0}/{1}] len={2} stable={3}/{4}" -f $i, $rounds, $txt.Length, $stable, $StableRounds)
    if ($stable -ge $StableRounds -and $last.Trim().Length -gt 0) { break }
}

if ([string]::IsNullOrWhiteSpace($last)) {
    Write-Host '!! no reply captured (TRAE not responding, or -Read format changed)'
    exit 1
}

$last | Set-Content -Encoding UTF8 $Out
Write-Host "==> saved: $Out ($($last.Length) chars)"
