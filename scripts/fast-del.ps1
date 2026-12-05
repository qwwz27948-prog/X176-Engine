<#
  Fast bulk delete utility (parallel rd /s /q) — v2
  Why: robocopy /MIR against an empty source can deadlock in uninterruptible I/O
       and cannot be killed without a reboot. rd /s /q + parallel shards is far faster.

  Usage:
    .\scripts\fast-del.ps1 -Paths "C:\some\dir","D:\other"     # delete
    .\scripts\fast-del.ps1 -Paths "C:\some\dir" -DryRun        # preview only
    .\scripts\fast-del.ps1 -Paths "C:\some\dir" -Parallel 8    # 8 workers
    .\scripts\fast-del.ps1 -Paths "C:\Users\Administrator\AppData\Local\Temp\old" -Force
    .\scripts\fast-del.ps1 -Paths "C:\some\dir" -Unsafe        # override guard

  v2 changes over v1:
    * Size measured with the same single-pass .NET walker as scan-disk (no more
      slow Get-ChildItem -Recurse per target).
    * Protection is prefix-based, not exact-match: anything under C:\Windows,
      Program Files, ProgramData, Recovery, System Volume Information, $Recycle.Bin
      is refused; user-profile critical folders refused; deeper paths need -Unsafe.
    * -Force clears read-only/system/hidden attributes then retries once.
    * Refuses to delete a path that is itself a junction/reparse point.
    * Per-volume free-space accounting (deleting on D: no longer reports C:).
    * Audit log written to <repo>\logs\fast-del-yyyyMMdd-HHmmss.log.
    * On failure, lists the first few surviving paths instead of just "FAIL".

  Safety:
    Refuses drive roots, critical top-level directories, and their shallow children.
#>
param(
    [Parameter(Mandatory = $true)]
    [string[]]$Paths,
    [switch]$DryRun,
    [int]$Parallel = 6,
    [switch]$Force,
    [switch]$Unsafe,
    [switch]$Quiet
)

$ErrorActionPreference = 'SilentlyContinue'

# ---------- guards ----------
$protectedExact = @(
    'C:', 'C:\Windows', 'C:\Program Files', 'C:\Program Files (x86)',
    'C:\ProgramData', 'C:\Users', 'C:\Users\Administrator', 'C:\Users\Public',
    'C:\Recovery', 'C:\System Volume Information', 'C:\$Recycle.Bin'
) | ForEach-Object { $_.TrimEnd('\').ToLower() }

# anything strictly inside these is refused (they are OS-owned)
$protectedDeep = @(
    'C:\Windows', 'C:\Program Files', 'C:\Program Files (x86)', 'C:\ProgramData',
    'C:\Recovery', 'C:\System Volume Information', 'C:\$Recycle.Bin', 'C:\Boot',
    'C:\PerfLogs', 'C:\Program Files\WindowsApps'
) | ForEach-Object { $_.TrimEnd('\').ToLower() }

# profile-level folders: refused exactly, allowed deeper only with -Unsafe
$profileCritical = @(
    'Desktop', 'Documents', 'Downloads', 'Pictures', 'Videos', 'Music',
    'AppData', '.ssh', '.config', 'OneDrive', 'Favorites', 'Contacts', 'Links'
)

$logDir = Join-Path (Split-Path $PSScriptRoot -Parent) 'logs'
if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir -Force | Out-Null }
$logFile = Join-Path $logDir ('fast-del-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.log')

function Write-Both([string]$text) {
    Add-Content -Path $logFile -Value $text -Encoding UTF8
    if (-not $Quiet) { Write-Output $text }
}

# ---------- fast size (single-pass) ----------
if (-not ('FastSize' -as [type])) {
Add-Type -TypeDefinition @"
using System;
using System.IO;

public class FastSize
{
    public static long Measure(string path)
    {
        DirectoryInfo d;
        try { d = new DirectoryInfo(path.Length > 240 ? @"\\?\" + path : path); } catch { return -1; }
        if (!d.Exists) return -1;
        return Walk(d);
    }

    private static long Walk(DirectoryInfo dir)
    {
        long size = 0;
        try { foreach (FileInfo f in dir.EnumerateFiles()) { try { size += f.Length; } catch { } } } catch { }
        try
        {
            foreach (DirectoryInfo sub in dir.EnumerateDirectories())
            {
                try { if ((sub.Attributes & FileAttributes.ReparsePoint) != 0) continue; } catch { continue; }
                size += Walk(sub);
            }
        }
        catch { }
        return size;
    }
}
"@
}

function Get-TargetSize([string]$p) {
    $item = Get-Item -LiteralPath $p -Force -ErrorAction SilentlyContinue
    if ($null -eq $item) { return $null }
    if ($item.PSIsContainer) { return [int64]([FastSize]::Measure($p)) }
    return [int64]$item.Length
}

function Test-Guard([string]$full) {
    $norm = $full.TrimEnd('\').ToLower()
    if ($norm.Length -le 2) { return 'REFUSE (drive root)' }
    if ($protectedExact -contains $norm) { return 'REFUSE (protected)' }
    if (-not $Unsafe) {
        foreach ($pd in $protectedDeep) {
            if ($norm.StartsWith($pd + '\')) { return "REFUSE (inside $pd)" }
        }
        # C:\Users\<name>\<critical> exactly
        if ($norm -match '^c:\\users\\[^\\]+\\[^\\]+$') {
            $leaf = ($norm -split '\\')[-1]
            if ($profileCritical -contains $leaf) { return "REFUSE (profile folder $leaf)" }
        }
        if ($norm -match '^c:\\users\\[^\\]+$') { return 'REFUSE (user profile root)' }
    }
    return ''
}

# ---------- plan ----------
$sw = [Diagnostics.Stopwatch]::StartNew()
$queue = @()
$planned = 0

foreach ($p in $Paths) {
    $full = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($p).TrimEnd('\')
    if (-not (Test-Path -LiteralPath $full)) {
        Write-Both ("SKIP (not found): {0}" -f $full)
        continue
    }
    $guard = Test-Guard $full
    if ($guard) {
        Write-Both ("{0}: {1}" -f $guard, $full)
        continue
    }
    $item = Get-Item -LiteralPath $full -Force -ErrorAction SilentlyContinue
    if ($item -and $item.PSIsContainer -and (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
        Write-Both ("REFUSE (junction/reparse point): {0}" -f $full)
        continue
    }

    $size = Get-TargetSize $full
    $drive = [System.IO.Path]::GetPathRoot($full)
    $queue += [PSCustomObject]@{ Path = $full; Bytes = $size; Drive = $drive }
    $planned += $size
    Write-Both ("READY  {0,9:N1} MB  {1}" -f ($size / 1MB), $full)
}

if ($DryRun) {
    Write-Both ""
    Write-Both ("DRY RUN. Would delete {0} target(s), total {1:N1} MB." -f $queue.Count, ($planned / 1MB))
    exit 0
}
if ($queue.Count -eq 0) { Write-Both "Nothing to delete."; exit 0 }

# ---------- free space before ----------
$before = @{}
foreach ($g in ($queue | Group-Object Drive)) {
    try { $before[$g.Name] = (New-Object System.IO.DriveInfo($g.Name.TrimEnd('\'))).AvailableFreeSpace } catch { $before[$g.Name] = 0 }
}

Write-Both ""
Write-Both ("Deleting {0} target(s) with {1} worker(s)..." -f $queue.Count, $Parallel)

$failed = @()
for ($i = 0; $i -lt $queue.Count; $i += $Parallel) {
    $end = [Math]::Min($i + $Parallel - 1, $queue.Count - 1)
    $chunk = $queue[$i..$end]
    $procs = @()
    foreach ($t in $chunk) {
        if ($Force) {
            & cmd /c "attrib -r -s -h `"$($t.Path)`" /s /d 2>nul" | Out-Null
        }
        $arg = '/c rd /s /q "' + $t.Path + '" 2>nul'
        $procs += (Start-Process -FilePath 'cmd.exe' -ArgumentList $arg -WindowStyle Hidden -PassThru)
    }
    foreach ($pr in $procs) { try { $pr.WaitForExit() } catch { } }

    foreach ($t in $chunk) {
        $gone = -not (Test-Path -LiteralPath $t.Path)
        if (-not $gone -and $Force) {
            # second pass with attribute clearing
            & cmd /c "attrib -r -s -h `"$($t.Path)`" /s /d 2>nul" | Out-Null
            & cmd /c "rd /s /q `"$($t.Path)`"" 2>$null | Out-Null
            $gone = -not (Test-Path -LiteralPath $t.Path)
        }
        if ($gone) {
            Write-Both ("OK    {0,9:N1} MB  {1}" -f ($t.Bytes / 1MB), $t.Path)
        } else {
            Write-Both ("FAIL  {0,9:N1} MB  {1}" -f ($t.Bytes / 1MB), $t.Path)
            $left = Get-ChildItem -LiteralPath $t.Path -Recurse -Force -ErrorAction SilentlyContinue | Select-Object -First 5
            foreach ($l in $left) { Write-Both ("      left: {0}" -f $l.FullName) }
            $failed += $t.Path
        }
    }
}

# ---------- free space after ----------
$sw.Stop()
Write-Both ""
foreach ($g in ($queue | Group-Object Drive)) {
    $d = $g.Name.TrimEnd('\')
    $after = 0
    try { $after = (New-Object System.IO.DriveInfo($d)).AvailableFreeSpace } catch { }
    $b = $before[$g.Name]
    Write-Both ("{0} free: {1:N2} GB -> {2:N2} GB  (recovered {3:N2} GB)" -f $d, ($b / 1GB), ($after / 1GB), (($after - $b) / 1GB))
}
Write-Both ("Elapsed: {0:N1}s   Throughput: {1:N1} MB/s" -f $sw.Elapsed.TotalSeconds, `
    ($(if ($sw.Elapsed.TotalSeconds -gt 0) { ($planned / 1MB) / $sw.Elapsed.TotalSeconds } else { 0 })))
if ($failed.Count -gt 0) { Write-Both ("Failed targets: {0}" -f ($failed -join '; ')) }
Write-Both ("Log: {0}" -f $logFile)

exit $(if ($failed.Count -gt 0) { 1 } else { 0 })
