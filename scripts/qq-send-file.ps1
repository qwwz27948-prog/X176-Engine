param([string]$Shot = 'C:\X176\shots\qq_sent_r3.png')
$ErrorActionPreference = 'Continue'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public class QQSend {
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
}
"@
$AE=[System.Windows.Automation.AutomationElement]; $TS=[System.Windows.Automation.TreeScope]
$proc=Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if(-not $proc){Write-Output NO_QQ; exit 2}
$h=$proc.MainWindowHandle
[QQSend]::SetProcessDPIAware() | Out-Null
[QQSend]::ShowWindow($h,9) | Out-Null
[QQSend]::SetForegroundWindow($h) | Out-Null
Start-Sleep -Milliseconds 500
$win=$AE::FromHandle($h)
$condDlg=New-Object System.Windows.Automation.PropertyCondition($AE::ClassNameProperty,'q-dialog')
$dlg=$win.FindFirst($TS::Descendants,$condDlg)
if(-not $dlg){Write-Output NO_DIALOG; exit 3}
$condBtn=New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty,[System.Windows.Automation.ControlType]::Button)
$send=$null
foreach($b in $dlg.FindAll($TS::Descendants,$condBtn)){
  if($b.Current.ClassName -like '*q-button--primary*' -and $b.Current.IsEnabled){$send=$b; break}
}
if(-not $send){Write-Output NO_DIALOG_SEND_BUTTON; exit 4}
Write-Output ('DIALOG_SEND=' + $send.Current.Name + ' enabled=' + $send.Current.IsEnabled)
$send.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
Start-Sleep -Milliseconds 3500
$dlg2=$win.FindFirst($TS::Descendants,$condDlg)
Write-Output ('DIALOG_CLOSED=' + (-not $dlg2))
Start-Sleep -Milliseconds 2500
$found=@()
foreach($e in $win.FindAll($TS::Descendants,[System.Windows.Automation.Condition]::TrueCondition)){
  $c=$e.Current
  if($c.Name -match '00r3\.apk' -or ($c.ClassName -match 'file-name' -and $c.Name)){
    $found += ($c.ControlType.ProgrammaticName + '|' + $c.ClassName + '|' + $c.Name)
  }
}
Write-Output ('MATCHES=' + $found.Count)
$found | Select-Object -Last 8 | ForEach-Object { Write-Output $_ }
Try { [System.Windows.Forms.Clipboard]::Clear() } Catch {}
$wr=$win.Current.BoundingRectangle
$bmp=New-Object System.Drawing.Bitmap([int]$wr.Width,[int]$wr.Height)
$g=[System.Drawing.Graphics]::FromImage($bmp)
$g.CopyFromScreen([int]$wr.X,[int]$wr.Y,0,0,(New-Object System.Drawing.Size([int]$wr.Width,[int]$wr.Height)))
$bmp.Save($Shot,[System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $bmp.Dispose()
Write-Output ('SHOT=' + $Shot)
if($dlg2){exit 5}
Write-Output 'SEND_OK'
exit 0
