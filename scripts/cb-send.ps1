# 通过界面把一条消息发给 CodeBuddy CN（等价于人工打开窗口 → 粘贴 → 回车）
#
# 用法：powershell -ExecutionPolicy Bypass -File cb-send.ps1 -Text "任务内容" [-Shot 截图路径]
#
# 关键前提（都是实测踩出来的）：
#   1. PowerShell 必须先 SetProcessDPIAware()，否则 GetWindowRect/SetCursorPos 用的坐标系
#      和真实的物理像素差 1.25 倍，点击会全部打偏（表现为“粘贴没反应”）
#   2. 不要用 SendKeys 直接打中文（不支持），只能用剪贴板 + Ctrl+V
#   3. 粘完后焦点可能被别处抢走，必须再点一次输入区，再按 Enter 才会发送
#   4. 输入区位置随窗口大小变化，用相对坐标：x = 45%宽，y = 底边上方 135px
param(
    [Parameter(Mandatory = $true)][string]$Text,
    [string]$Shot = ''
)
$ErrorActionPreference = 'Continue'

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public class CbWin {
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
  [DllImport("user32.dll")] public static extern void SwitchToThisWindow(IntPtr h, bool alt);
  [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
  [DllImport("user32.dll")] public static extern void mouse_event(uint f, uint dx, uint dy, uint d, IntPtr e);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
}
"@
[CbWin]::SetProcessDPIAware() | Out-Null

$p = Get-Process 'CodeBuddy CN' -ErrorAction SilentlyContinue |
     Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if (-not $p) { Write-Output 'NO_CODEBUDDY'; exit 2 }
$h = $p.MainWindowHandle

[CbWin]::SwitchToThisWindow($h, $true) | Out-Null
Start-Sleep -Milliseconds 700
if ([CbWin]::GetForegroundWindow() -ne $h) { Write-Output 'NOT_FOREGROUND'; exit 3 }

$r = New-Object CbWin+RECT
[CbWin]::GetWindowRect($h, [ref]$r) | Out-Null
$w = $r.R - $r.L
$x = [int]($r.L + $w * 0.45)
$y = [int]($r.B - 135)

function Click($cx, $cy) {
    [CbWin]::SetCursorPos($cx, $cy) | Out-Null
    Start-Sleep -Milliseconds 180
    [CbWin]::mouse_event(0x0002, 0, 0, 0, [IntPtr]::Zero)
    Start-Sleep -Milliseconds 70
    [CbWin]::mouse_event(0x0004, 0, 0, 0, [IntPtr]::Zero)
}

Click $x $y
Start-Sleep -Milliseconds 400
Set-Clipboard -Value $Text
[System.Windows.Forms.SendKeys]::SendWait('^v')
Start-Sleep -Milliseconds 900

# 再点一次输入区拿回焦点，然后回车发送
Click $x $y
Start-Sleep -Milliseconds 350
[System.Windows.Forms.SendKeys]::SendWait('{ENTER}')
Start-Sleep -Milliseconds 1200

if ($Shot) {
    $r2 = New-Object CbWin+RECT
    [CbWin]::GetWindowRect($h, [ref]$r2) | Out-Null
    $bmp = New-Object System.Drawing.Bitmap ($r2.R - $r2.L), ($r2.B - $r2.T)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.CopyFromScreen($r2.L, $r2.T, 0, 0,
        (New-Object System.Drawing.Size ($r2.R - $r2.L), ($r2.B - $r2.T)))
    $bmp.Save($Shot, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose()
}
Write-Output 'SENT'
exit 0
