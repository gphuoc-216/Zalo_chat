# Run the JavaFX ClientApp (ServerMain must be running).
# Usage:  .\scripts\run-client.ps1                          (connects to the group server over Radmin)
#         .\scripts\run-client.ps1 -ServerHost localhost     (server on this machine)
# Needs only JDK 17 installed; Maven is downloaded automatically by mvnw.cmd.
# The IP must be in the SAN of client\certs\server.crt (see scripts\gen-certs.bat <LAN_IP>).
param([string]$ServerHost = '26.50.180.65')
$root = Split-Path -Parent $PSScriptRoot
# load-env.ps1 is gitignored (server secrets); client machines do not need it.
if (Test-Path "$PSScriptRoot\load-env.ps1") { . "$PSScriptRoot\load-env.ps1" }

# Major Java version of a JDK folder, read from its 'release' file (0 if not a JDK).
function Get-JdkMajor([string]$dir) {
  if (-not $dir -or -not (Test-Path "$dir\bin\javac.exe") -or -not (Test-Path "$dir\release")) { return 0 }
  $line = Select-String -Path "$dir\release" -Pattern '^JAVA_VERSION="(\d+)(\.(\d+))?' | Select-Object -First 1
  if (-not $line) { return 0 }
  $m = $line.Matches[0].Groups
  if ($m[1].Value -eq '1') { return [int]$m[3].Value }  # old style "1.8.0" = Java 8
  return [int]$m[1].Value
}

# A pre-set JAVA_HOME may point to an old JDK (e.g. 1.8): only keep it if it is 17+.
if ((Get-JdkMajor $env:JAVA_HOME) -lt 17) {
  $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Java', 'C:\Program Files\Microsoft', 'C:\Program Files\Zulu', 'C:\Program Files\BellSoft' -Directory -ErrorAction SilentlyContinue |
         Where-Object { (Get-JdkMajor $_.FullName) -ge 17 } |
         Sort-Object { Get-JdkMajor $_.FullName } | Select-Object -First 1
  if (-not $jdk) {
    Write-Host "Need JDK 17 or newer (current JAVA_HOME = '$env:JAVA_HOME')." -ForegroundColor Red
    Write-Host 'Install JDK 17: https://adoptium.net/temurin/releases/?version=17 then run this script again.' -ForegroundColor Red
    exit 1
  }
  $env:JAVA_HOME = $jdk.FullName
}
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$env:CHAT_HOST = $ServerHost
Write-Host "JAVA_HOME = $env:JAVA_HOME | server = $ServerHost"

Set-Location $root
# Use an installed Maven when there is one (no download); otherwise mvnw.cmd fetches it once.
$mvn = if (Get-Command mvn -ErrorAction SilentlyContinue) { 'mvn' } else { '.\mvnw.cmd' }
& $mvn -q -DskipTests install
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $mvn -pl client javafx:run
