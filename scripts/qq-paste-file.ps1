param(
    [Parameter(Mandatory=$true)][string]$File,
    [string]$Shot = 'C:\X176\shots\qq_paste_r3.png'
)
$ErrorActionPreference = 'Continue'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public class QQW {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
}
"@

$expectedChat = [string]([char]0x6211) + [char]0x7684 + [char]0x624B + [char]0x673A
$AE = [System.Windows.Automation.AutomationElement]
$TS = [System.Windows.Automation.TreeScope]

if (-not (Test-Path -LiteralPath $File)) { Write-Output ('NO_FILE:' + $File); exit 2 }
$fileInfo = Get-Item -LiteralPath $File
$hash = (Get-FileHash -LiteralPath $File -Algorithm SHA256).Hash
Write-Output ('FILE=' + $fileInfo.FullName)
Write-Output ('BYTES=' + $fileInfo.Length)
Write-Output ('SHA256=' + $hash)

$proc = Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if (-not $proc) { Write-Output 'NO_QQ'; exit 2 }
$h = $proc.MainWindowHandle
[QQW]::SetProcessDPIAware() | Out-Null
[QQW]::ShowWindow($h, 9) | Out-Null
[QQW]::SetForegroundWindow($h) | Out-Null
Start-Sleep -Milliseconds 700
if ([QQW]::GetForegroundWindow() -ne $h) { Write-Output 'NOT_FOREGROUND'; exit 3 }

$win = $AE::FromHandle($h)
$condHdr = New-Object System.Windows.Automation.PropertyCondition($AE::ClassNameProperty, 'chat-header__contact-name')
$hdr = $win.FindFirst($TS::Descendants, $condHdr)
if (-not $hdr) { Write-Output 'NO_CHAT_HEADER'; exit 4 }
Write-Output ('CHAT_REPR=' + (($hdr.Current.Name.ToCharArray() | ForEach-Object { 'U+' + ('{0:X4}' -f [int]$_) }) -join ' '))
if ($hdr.Current.Name -ne $expectedChat) { Write-Output 'WRONG_CHAT'; exit 5 }

$editor = $null
foreach ($e in $win.FindAll($TS::Descendants, [System.Windows.Automation.Condition]::TrueCondition)) {
    if ($e.Current.ClassName -like '*qq-msg-editor*') { $editor = $e; break }
}
if (-not $editor) { Write-Output 'NO_EDITOR'; exit 6 }
$editor.SetFocus()
Start-Sleep -Milliseconds 400

$files = New-Object System.Collections.Specialized.StringCollection
$files.Add($fileInfo.FullName) | Out-Null
$clipOk = $false
for ($i = 0; $i -lt 4 -and -not $clipOk; $i++) {
    try {
        [System.Windows.Forms.Clipboard]::SetFileDropList($files)
        $clipOk = $true
    } catch {
        Start-Sleep -Milliseconds 300
    }
}
if (-not $clipOk) { Write-Output 'CLIPBOARD_FAILED'; exit 7 }
Start-Sleep -Milliseconds 250
[System.Windows.Forms.SendKeys]::SendWait('^v')
Start-Sleep -Milliseconds 3000

$sendEnabled = $false
$sendBtn = $null
$condBtn = New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty, [System.Windows.Automation.ControlType]::Button)
foreach ($b in $win.FindAll($TS::Descendants, $condBtn)) {
    if ($b.Current.ClassName -eq 'send-msg') {
        $sendBtn = $b
        $sendEnabled = $b.Current.IsEnabled
        break
    }
}
Write-Output ('SEND_ENABLED=' + $sendEnabled)

Write-Output '--- file/attach/editor elements after paste ---'
foreach ($e in $win.FindAll($TS::Descendants, [System.Windows.Automation.Condition]::TrueCondition)) {
    $c = $e.Current
    if ($c.ClassName -match 'file|attach|upload|editor|msg' -or $c.Name -match '\.apk|KB|MB') {
        Write-Output ($c.ControlType.ProgrammaticName + ' | ' + $c.ClassName + ' | ' + $c.Name)
    }
}

$wr = $win.Current.BoundingRectangle
$bmp = New-Object System.Drawing.Bitmap([int]$wr.Width, [int]$wr.Height)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.CopyFromScreen([int]$wr.X, [int]$wr.Y, 0, 0, (New-Object System.Drawing.Size([int]$wr.Width, [int]$wr.Height)))
$bmp.Save($Shot, [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $bmp.Dispose()
Write-Output ('SHOT=' + $Shot)
if (-not $sendEnabled) { exit 8 }
Write-Output 'PASTED_OK'
exit 0
