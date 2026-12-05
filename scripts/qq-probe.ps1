Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$AE=[System.Windows.Automation.AutomationElement]; $TS=[System.Windows.Automation.TreeScope]
$proc=Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if(-not $proc){Write-Output NO_QQ; exit 2}
$win=$AE::FromHandle($proc.MainWindowHandle)
$condHdr=New-Object System.Windows.Automation.PropertyCondition($AE::ClassNameProperty,'chat-header__contact-name')
$hdr=$win.FindFirst($TS::Descendants,$condHdr)
Write-Output ('CHAT=' + $hdr.Current.Name)
$condBtn=New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty,[System.Windows.Automation.ControlType]::Button)
Write-Output '--- buttons ---'
foreach($b in $win.FindAll($TS::Descendants,$condBtn)){ $c=$b.Current; if($c.Name -or $c.ClassName){ Write-Output ($c.ClassName + ' | ' + $c.Name + ' | enabled=' + $c.IsEnabled) } }
Write-Output '--- file/attach/editor elements ---'
foreach($e in $win.FindAll($TS::Descendants,[System.Windows.Automation.Condition]::TrueCondition)){
  $c=$e.Current
  if($c.ClassName -match 'file|attach|upload|editor|msg' -or $c.Name -match '文件|上传|我的手机'){
    Write-Output ($c.ControlType.ProgrammaticName + ' | ' + $c.ClassName + ' | ' + $c.Name)
  }
}
