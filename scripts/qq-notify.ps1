# QQ 通知：向电脑端 QQ 的指定会话发送一条纯文本（默认 N1 = 手机端「我的电脑/我的手机」通道）
# 用法：powershell -ExecutionPolicy Bypass -File qq-notify.ps1 -Text "即将调用 ADB"
#
# 实现要点（踩过的坑）：
#   · 不点鼠标：直接 AutomationElement.SetFocus() 聚焦编辑框，避免误点到别的窗口
#   · QQ 输入框是 ProseMirror 富文本，SetValue 无效，只能剪贴板 + Ctrl+V
#   · 发送按钮 class = send-msg，文本为空时 Enabled=false
param(
    [Parameter(Mandatory = $true)][string]$Text,
    [string]$Chat = ''
)
$ErrorActionPreference = 'Continue'

Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Windows.Forms
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public class F {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
}
"@

$AE = [System.Windows.Automation.AutomationElement]
$TS = [System.Windows.Automation.TreeScope]

$proc = Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if (-not $proc) { Write-Output 'NO_QQ'; exit 2 }
$h = $proc.MainWindowHandle
[F]::ShowWindow($h, 9) | Out-Null
[F]::SetForegroundWindow($h) | Out-Null
Start-Sleep -Milliseconds 700
if ([F]::GetForegroundWindow() -ne $h) { Write-Output 'NOT_FOREGROUND'; exit 3 }

$win = $AE::FromHandle($h)

# 会话不对就搜索切换（搜索框支持 ValuePattern，可以直接写值，无需点鼠标）
$condHdr = New-Object System.Windows.Automation.PropertyCondition($AE::ClassNameProperty, 'chat-header__contact-name')
$hdr = $win.FindFirst($TS::Descendants, $condHdr)
if (-not $hdr) { Write-Output 'NO_CHAT_HEADER'; exit 4 }
if ($Chat -ne '' -and $hdr.Current.Name -ne $Chat) {
    $condEdit = New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty, [System.Windows.Automation.ControlType]::Edit)
    $se = $win.FindFirst($TS::Descendants, $condEdit)
    if (-not $se) { Write-Output 'NO_SEARCH_EDIT'; exit 5 }
    $se.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($Chat)
    Start-Sleep -Milliseconds 2600
    $condItem = New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty, [System.Windows.Automation.ControlType]::ListItem)
    $picked = $false
    foreach ($it in $win.FindAll($TS::Descendants, $condItem)) {
        $c = $it.Current
        if ($c.Name -like ($Chat + ' (*') -and $c.ClassName -like '*search-result*') {
            $it.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
            $picked = $true
            break
        }
    }
    if (-not $picked) { Write-Output ('NO_SUCH_CHAT:' + $Chat); exit 6 }
    Start-Sleep -Milliseconds 2200
    $hdr = $win.FindFirst($TS::Descendants, $condHdr)
    if (-not $hdr -or $hdr.Current.Name -ne $Chat) { Write-Output ('WRONG_CHAT:' + $hdr.Current.Name); exit 7 }
}

# 编辑框：SetFocus + 剪贴板 + Ctrl+V
$editor = $null
foreach ($e in $win.FindAll($TS::Descendants, [System.Windows.Automation.Condition]::TrueCondition)) {
    if ($e.Current.ClassName -like '*qq-msg-editor*') { $editor = $e; break }
}
if (-not $editor) { Write-Output 'NO_EDITOR'; exit 8 }
$editor.SetFocus()
Start-Sleep -Milliseconds 350
Set-Clipboard -Value $Text
[System.Windows.Forms.SendKeys]::SendWait('^v')
Start-Sleep -Milliseconds 900

# 发送：必须 UIA Invoke 点「发送」按钮。
# 实测 Enter / Ctrl+Enter 在这台机器上都会被当成换行，消息只停在输入框里发不出去。
$condBtn = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::Button)
$invoked = $false
foreach ($b in $win.FindAll($TS::Descendants, $condBtn)) {
    if ($b.Current.ClassName -eq 'send-msg' -and $b.Current.IsEnabled) {
        $b.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
        $invoked = $true
        break
    }
}
if (-not $invoked) { Write-Output 'NO_SEND_BUTTON'; exit 9 }
Start-Sleep -Milliseconds 1400

# 校验：发送成功后输入框清空，send-msg 变回 disabled
foreach ($b in $win.FindAll($TS::Descendants, $condBtn)) {
    if ($b.Current.ClassName -eq 'send-msg' -and $b.Current.IsEnabled) {
        Write-Output 'SEND_NOT_CONFIRMED'
        exit 9
    }
}
Write-Output 'SENT'
exit 0
