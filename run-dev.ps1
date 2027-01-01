$ErrorActionPreference = "Stop"

if ($env:JAVA_HOME) {
  $env:Path = "$env:JAVA_HOME\bin;$env:Path"
}

$jar = Get-ChildItem ".\owlplug-client\target\owlplug-client-*.jar" |
  Where-Object { $_.Name -notlike "*.original" } |
  Sort-Object LastWriteTime -Descending |
  Select-Object -First 1

if ($null -eq $jar) {
  throw "No runnable owlplug-client jar found. Run .\build-dev.ps1 first."
}

java.exe -jar $jar.FullName
