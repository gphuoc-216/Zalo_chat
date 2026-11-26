# Send ONE test OTP email through the real SMTP configured in load-env.ps1.
# Usage:  .\scripts\smtp-check.ps1 [recipient@gmail.com]   (default: SMTP_USER itself)
param([string]$To = '')
$root = Split-Path -Parent $PSScriptRoot
. "$PSScriptRoot\load-env.ps1"
Set-Location $root
mvn -q -DskipTests install
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
if ($To) { mvn -q -pl server exec:java@smtp-check "-Dexec.args=$To" } else { mvn -q -pl server exec:java@smtp-check }
exit $LASTEXITCODE
