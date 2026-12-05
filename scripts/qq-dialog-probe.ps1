Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$AE=[System.Windows.Automation.AutomationElement]; $TS=[System.Windows.Automation.TreeScope]
$proc=Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
$win=$AE::FromHandle($proc.MainWindowHandle)
$condBtn=New-Object System.Windows.Automation.PropertyCondition($AE::ControlTypeProperty,[System.Windows.Automation.ControlType]::Button)
foreach($b in $win.FindAll($TS::Descendants,$condBtn)){
  $c=$b.Current
  $cp=($c.Name.ToCharArray() | ForEach-Object { 'U+' + ('{0:X4}' -f [int]$_) }) -join ' '
  Write-Output ('BTN class=' + $c.ClassName + ' enabled=' + $c.IsEnabled + ' name=' + $cp)
}
Write-Output '--- panes/windows with file/send classes ---'
foreach($e in $win.FindAll($TS::Descendants,[System.Windows.Automation.Condition]::TrueCondition)){
  $c=$e.Current
  if($c.ClassName -match 'dialog|modal|send|file' -or $c.ControlType -eq [System.Windows.Automation.ControlType]::Window){
    Write-Output ($c.ControlType.ProgrammaticName + ' | class=' + $c.ClassName + ' | name=' + $c.Name)
  }
}
