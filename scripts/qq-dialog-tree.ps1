Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$AE=[System.Windows.Automation.AutomationElement]; $TS=[System.Windows.Automation.TreeScope]
$proc=Get-Process QQ -ErrorAction SilentlyContinue | Where-Object { $_.MainWindowHandle -ne 0 } | Select-Object -First 1
$win=$AE::FromHandle($proc.MainWindowHandle)
$condDlg=New-Object System.Windows.Automation.PropertyCondition($AE::ClassNameProperty,'q-dialog')
$dlg=$win.FindFirst($TS::Descendants,$condDlg)
if(-not $dlg){Write-Output NO_DIALOG; exit 2}
Write-Output ('DIALOG rect=' + $dlg.Current.BoundingRectangle)
foreach($e in $dlg.FindAll($TS::Descendants,[System.Windows.Automation.Condition]::TrueCondition)){
  $c=$e.Current
  $cp=($c.Name.ToCharArray() | ForEach-Object { 'U+' + ('{0:X4}' -f [int]$_) }) -join ' '
  $pats=''
  foreach($p in $e.GetSupportedPatterns()){ $pats += $p.ProgrammaticName + ',' }
  Write-Output ($c.ControlType.ProgrammaticName + ' | class=' + $c.ClassName + ' | name=' + $cp + ' | patterns=' + $pats)
}
