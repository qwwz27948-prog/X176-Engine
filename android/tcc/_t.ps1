function T {
  $body = 'abc'
  $out = New-Object System.Text.StringBuilder
  $s = $false; $e = 0; $kept = 0
  $tail = ''
  $k = 0
  while ($k -lt $body.Length) {
    $c = $body[$k]
    $k++
    if (IsSpc $c) { $s = $true; continue }
    if ($c -eq '/' -and $k -lt $body.Length -and ($body[$k] -eq '/' -or $body[$k] -eq '*')) {
      $tail = $body.Substring($k - 1)
      break
    }
    if ($s -and $out.Length -gt 0) {
      $prev = $out[$out.Length - 1]
      $keep = $false
      if ((IsId $prev) -and (IsId $c)) { $keep = $true }
      elseif ($out.Length -ge 2 -and $out[0] -eq '#' -and $out[1] -eq 'd' -and $kept -lt 2 -and $e -eq 0) { $keep = $true }
      if ($keep) { [void]$out.Append(' '); $kept++ }
    }
    $s = $false
    if ($c -eq '(') { $e++ }
    if ($c -eq ')') { $e-- }
    if ($c -eq '\' -or $c -eq '"') { [void]$out.Append('\') }
    [void]$out.Append($c)
  }
  if ($out.Length -gt 0) {
    [void]$out.ToString()
  }
}
