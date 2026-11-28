# Run the JavaFX ClientApp (ServerMain must be running).
# Usage:  .\scripts\run-client.ps1                          (connects to the group server over Radmin)
#         .\scripts\run-client.ps1 -ServerHost localhost     (server on this machine)
# Needs only JDK 17 installed; Maven is downloaded automatically by mvnw.cmd.
# The IP must be in the SAN of client\certs\server.crt (see scripts\gen-certs.bat <LAN_IP>).
param([string]$ServerHost = '26.50.180.65')
$root = Split-Path -Parent $PSScriptRoot
# load-env.ps1 is gitignored (server secrets); client machines do not need it.
if (Test-Path "$PSScriptRoot\load-env.ps1") { . "$PSScriptRoot\load-env.ps1" }

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
  $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Java', 'C:\Program Files\Microsoft' -Directory -ErrorAction SilentlyContinue |
         Where-Object { $_.Name -match '^jdk-?17' } | Select-Object -First 1
  if (-not $jdk) {
    Write-Host 'JDK 17 not found. Install it: https://adoptium.net/temurin/releases/?version=17' -ForegroundColor Red
    exit 1
  }
  $env:JAVA_HOME = $jdk.FullName
}
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$env:CHAT_HOST = $ServerHost
Write-Host "JAVA_HOME = $env:JAVA_HOME | server = $ServerHost"

Set-Location $root
.\mvnw.cmd -q -DskipTests install
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
.\mvnw.cmd -pl client javafx:run
