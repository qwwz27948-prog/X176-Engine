param([string]$Out = 'C:\x176\shots\qq_now.png')
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public class W2 {
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
  [DllImport("user32.dll")] public static extern void SwitchToThisWindow(IntPtr h, bool alt);
}
"@
[W2]::SetProcessDPIAware() | Out-Null
$AE = [System.Windows.Automation.AutomationElement]
$TS = [System.Windows.Automation.TreeScope]
$proc = Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if (-not $proc) { Write-Output 'NO_QQ'; exit 2 }
[W2]::SwitchToThisWindow($proc.MainWindowHandle, $true) | Out-Null
Start-Sleep -Milliseconds 900
$win = $AE::FromHandle($proc.MainWindowHandle)
$condHdr = New-Object System.Windows.Automation.PropertyCondition($AE::ClassNameProperty, 'chat-header__contact-name')
$hdr = $win.FindFirst($TS::Descendants, $condHdr)
Write-Output ('CHAT=' + $hdr.Current.Name)
$lines = New-Object System.Collections.ArrayList
foreach ($e in $win.FindAll($TS::Descendants, [System.Windows.Automation.Condition]::TrueCondition)) {
    $c = $e.Current
    if ($c.ClassName -match 'chat-msg|msg-text|bubble|message') {
        $n = $c.Name
        if ($n -and $n.Trim().Length -gt 0) { [void]$lines.Add(($c.ClassName + '|' + $n)) }
    }
}
$lines | Set-Content -Encoding UTF8 'C:\x176\shots\qq_text.txt'
Write-Output ('ELEMS=' + $lines.Count)
$wr = $win.Current.BoundingRectangle
$bmp = New-Object System.Drawing.Bitmap([int]$wr.Width, [int]$wr.Height)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.CopyFromScreen([int]$wr.X, [int]$wr.Y, 0, 0, (New-Object System.Drawing.Size([int]$wr.Width, [int]$wr.Height)))
$bmp.Save($Out, [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $bmp.Dispose()
Write-Output ('SHOT=' + $Out)
