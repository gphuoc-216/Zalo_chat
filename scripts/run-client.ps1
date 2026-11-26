# Run the JavaFX ClientApp (ServerMain must be running).
# Usage:  .\scripts\run-client.ps1                         (server on this machine)
#         .\scripts\run-client.ps1 -ServerHost 192.168.1.10  (server on another LAN machine)
# The IP must be in the SAN of client\certs\server.crt (see scripts\gen-certs.bat <LAN_IP>).
param([string]$ServerHost = '')
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot\load-env.ps1"
if ($ServerHost) { $env:CHAT_HOST = $ServerHost }
Set-Location $root
mvn -q -DskipTests install
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
mvn -pl client javafx:run
