# Run ServerMain (control port 5000 + media port 5001).  Usage:  .\scripts\run-server.ps1
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot\load-env.ps1"
Set-Location $root

if (-not (Get-NetTCPConnection -LocalPort 3306 -State Listen -ErrorAction SilentlyContinue)) {
  Write-Host 'MySQL is not running - starting D:\mysql\start-mysql.bat ...'
  Start-Process -FilePath 'cmd.exe' -ArgumentList '/c','D:\mysql\start-mysql.bat' -WindowStyle Hidden
  Start-Sleep -Seconds 12
}

$mvn = if (Get-Command mvn -ErrorAction SilentlyContinue) { 'mvn' } else { '.\mvnw.cmd' }
& $mvn -q -DskipTests install
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $mvn -pl server exec:java
