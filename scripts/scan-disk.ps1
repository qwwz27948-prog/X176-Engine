<#
  Fast full-disk scanner (single-pass) — v2
  Usage:
    .\scripts\scan-disk.ps1
    .\scripts\scan-disk.ps1 -Depth 2 -MinGB 1 -TopDirs 30
    .\scripts\scan-disk.ps1 -Root D:\ -TopFiles 50
    .\scripts\scan-disk.ps1 -Exclude 'C:\Windows\WinSxS','C:\$Recycle.Bin'
    .\scripts\scan-disk.ps1 -Export 'C:\x176\logs\disk-20261128.csv'

  v2 changes over v1:
    * Volume summary: total / used / free / scanned / coverage, so you can see
      "space accounted for" vs "space missing" (denied dirs, reserved files).
    * -Exclude: skip subtrees (still counted as unknown, reported separately).
    * Live progress heartbeat every 2s; -NoProgress to silence.
    * Permission-denied directories are counted, not silently swallowed.
    * Long paths (>240 chars) are read via \\?\ prefix instead of failing.
    * -Export writes CSV (dir rows + largest files).
    * -TopDirs caps directory rows; -MinGB filters.
    * Reuses the compiled type across runs in the same session.

  How it works:
    Uses .NET DirectoryInfo.EnumerateFiles / EnumerateDirectories and walks the tree once.
    Child totals are accumulated into parents on recursion return, so every directory gets
    its recursive size from a single traversal (vs Get-ChildItem which re-walks per folder).
#>
param(
    [string]$Root = 'C:\',
    [int]$Depth = 3,
    [double]$MinGB = 0.3,
    [int]$TopFiles = 25,
    [int]$TopDirs = 40,
    [string[]]$Exclude = @(),
    [string]$Export = '',
    [switch]$NoProgress
)

$ErrorActionPreference = 'SilentlyContinue'

if (-not ('DiskScanV2' -as [type])) {
Add-Type -TypeDefinition @"
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;

public class DiskScanV2
{
    public Dictionary<string, long> DirSizes = new Dictionary<string, long>(StringComparer.OrdinalIgnoreCase);
    public List<KeyValuePair<string, long>> Files = new List<KeyValuePair<string, long>>();
    public long FileCount = 0;
    public long DirCount = 0;
    public long DeniedCount = 0;
    public long ExcludedBytes = 0;
    public long ExcludedCount = 0;

    private List<string> excludes = new List<string>();
    private Stopwatch sw = new Stopwatch();
    private long lastBeat = 0;
    private int topFiles = 25;
    private bool quiet = false;
    private string lastPath = "";

    public void SetExcludes(string[] items)
    {
        excludes.Clear();
        if (items == null) return;
        foreach (string s in items)
        {
            if (string.IsNullOrEmpty(s)) continue;
            excludes.Add(Path.GetFullPath(s).TrimEnd('\\'));
        }
    }

    private bool IsExcluded(string full)
    {
        foreach (string e in excludes)
        {
            if (full.Equals(e, StringComparison.OrdinalIgnoreCase)) return true;
            if (full.StartsWith(e + "\\", StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    private static DirectoryInfo DI(string p)
    {
        // long-path support: >240 chars needs the \\?\ prefix
        if (p.Length > 240 && !p.StartsWith(@"\\?\")) return new DirectoryInfo(@"\\?\" + p);
        return new DirectoryInfo(p);
    }

    public void Run(string root, int top, bool silent)
    {
        topFiles = top;
        quiet = silent;
        sw.Start();
        Walk(DI(Path.GetFullPath(root)));
        sw.Stop();
        Files.Sort(delegate(KeyValuePair<string, long> a, KeyValuePair<string, long> b) { return b.Value.CompareTo(a.Value); });
        if (Files.Count > topFiles) Files.RemoveRange(topFiles, Files.Count - topFiles);
        if (!quiet) Console.Write("\r" + new string(' ', 120) + "\r");
    }

    private long Walk(DirectoryInfo dir)
    {
        string full;
        try { full = dir.FullName; } catch { DeniedCount++; return 0; }

        if (IsExcluded(full))
        {
            ExcludedCount++;
            return 0;
        }

        DirCount++;
        long size = 0;

        Beat(full);

        try
        {
            foreach (FileInfo f in dir.EnumerateFiles())
            {
                try
                {
                    long len = f.Length;
                    size += len;
                    size_acc += len;
                    FileCount++;
                    if (len >= 104857600L) Files.Add(new KeyValuePair<string, long>(f.FullName, len));
                }
                catch { DeniedCount++; }
            }
        }
        catch { DeniedCount++; }

        try
        {
            foreach (DirectoryInfo sub in dir.EnumerateDirectories())
            {
                try
                {
                    if ((sub.Attributes & FileAttributes.ReparsePoint) != 0) continue;
                }
                catch { continue; }
                size += Walk(sub);
            }
        }
        catch { DeniedCount++; }

        DirSizes[full] = size;
        return size;
    }

    private void Beat(string path)
    {
        if (quiet) return;
        lastPath = path;
        long ms = sw.ElapsedMilliseconds;
        if (ms - lastBeat < 2000) return;
        lastBeat = ms;
        string p = path.Length > 70 ? "..." + path.Substring(path.Length - 70) : path;
        Console.Write("\r[scan] {0:N0} files | {1,7:N1} GB | {2}", FileCount, size_acc / 1073741824.0, p);
    }

    public long size_acc = 0;
}
"@
}

$sw = [Diagnostics.Stopwatch]::StartNew()
$Root = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Root)
$Exclude = @($Exclude | ForEach-Object { $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($_) })
$scanner = New-Object DiskScanV2
if ($Exclude.Count -gt 0) { $scanner.SetExcludes($Exclude) }
$scanner.Run($Root, $TopFiles, [bool]$NoProgress)
$sw.Stop()

$rootTrim = $Root.TrimEnd('\')
$minBytes = $MinGB * 1GB

$rows = foreach ($kv in $scanner.DirSizes.GetEnumerator()) {
    $rel = $kv.Key.Substring($rootTrim.Length).TrimStart('\')
    if ($rel -eq '') { continue }
    $lv = ($rel -split '\\').Count
    if ($lv -gt $Depth) { continue }
    if ($kv.Value -lt $minBytes) { continue }
    [PSCustomObject]@{
        GB    = [math]::Round($kv.Value / 1GB, 2)
        Level = $lv
        Path  = $rel
    }
}

# ---------- volume accounting ----------
$scanned = 0
foreach ($kv in $scanner.DirSizes.GetEnumerator()) { if ($kv.Key.TrimEnd('\').Length -le $rootTrim.Length) { $scanned = $kv.Value } }
if ($scanned -eq 0) {
    $rootKey = if ($scanner.DirSizes.ContainsKey($Root)) { $Root } else { $rootTrim }
    $scanned = $scanner.DirSizes[$rootKey]
}

$volTotalGB = 0.0; $volFreeGB = 0.0; $volUsedGB = 0.0; $coverPct = 0.0; $gapGB = 0.0
try {
    $di = New-Object System.IO.DriveInfo($rootTrim)
    $volTotalGB = [math]::Round($di.TotalSize / 1GB, 2)
    $volFreeGB  = [math]::Round($di.AvailableFreeSpace / 1GB, 2)
    $volUsedGB  = [math]::Round(($di.TotalSize - $di.AvailableFreeSpace) / 1GB, 2)
    if ($volUsedGB -gt 0) { $coverPct = [math]::Round(100.0 * ($scanned / 1GB) / $volUsedGB, 1) }
    $gapGB = [math]::Round($volUsedGB - ($scanned / 1GB), 2)
} catch { }

Write-Output ("Root: {0}   Dirs: {1:N0}   Files: {2:N0}   Denied: {3:N0}   Excluded: {4:N0}   Elapsed: {5}s" -f `
    $Root, $scanner.DirCount, $scanner.FileCount, $scanner.DeniedCount, $scanner.ExcludedCount, [math]::Round($sw.Elapsed.TotalSeconds, 1))
Write-Output ("Scanned: {0:N2} GB" -f ($scanned / 1GB))
$isVolumeRoot = ($rootTrim -match '^[A-Za-z]:$')
if ($isVolumeRoot -and $volTotalGB -gt 0) {
    $covText = if ($coverPct -le 100) { "$coverPct%" } else { ">100%" }
    Write-Output ("Volume:  total {0:N2} GB | used {1:N2} GB | free {2:N2} GB | covered {3}" -f $volTotalGB, $volUsedGB, $volFreeGB, $covText)
    if ($coverPct -gt 100) {
        Write-Output ("Note: scanned exceeds used by {0:N2} GB - WinSxS/System32 hard links are counted once per link." -f (($scanned / 1GB) - $volUsedGB))
    } elseif ($gapGB -gt 0.05) {
        Write-Output ("Unaccounted: {0:N2} GB  (denied dirs, System Volume Information, shadow copies)" -f $gapGB)
    }
} elseif ($volTotalGB -gt 0) {
    Write-Output ("Subtree scan - volume coverage not applicable (volume free {0:N2} GB)." -f $volFreeGB)
}
Write-Output ""

Write-Output ("===== DIRECTORIES (depth <= {0}, >= {1} GB, top {2}) =====" -f $Depth, $MinGB, $TopDirs)
$rows | Sort-Object GB -Descending | Select-Object -First $TopDirs | Format-Table -AutoSize | Out-String -Width 200

if ($scanner.Files.Count -gt 0) {
    Write-Output ("===== LARGEST FILES (>= 100MB, top {0}) =====" -f $TopFiles)
    $scanner.Files | ForEach-Object {
        [PSCustomObject]@{
            GB   = [math]::Round($_.Value / 1GB, 2)
            File = $_.Key
        }
    } | Format-Table -AutoSize | Out-String -Width 200
}

if ($Export) {
    $dir = Split-Path -Parent $Export
    if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    $out = New-Object System.Collections.Generic.List[string]
    $out.Add('kind,gb,level,path')
    foreach ($r in ($rows | Sort-Object GB -Descending)) {
        $out.Add(('dir,{0},{1},"{2}"' -f $r.GB, $r.Level, $r.Path))
    }
    foreach ($f in $scanner.Files) {
        $out.Add(('file,{0},,"{1}"' -f ([math]::Round($f.Value / 1GB, 3)), $f.Key))
    }
    Set-Content -Path $Export -Value $out -Encoding UTF8
    Write-Output ("Exported: {0}" -f $Export)
}
