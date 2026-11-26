@echo off
rem Sinh server\certs\server.p12 (private key, CHI o server) va client\certs\server.crt (public cert cho client).
rem Dung: set CHAT_CERT_PASSWORD=mat-khau-keystore  roi chay scripts\gen-certs.bat [IP-LAN]
rem Demo 2 may: scripts\gen-certs.bat 192.168.1.10   (IP LAN cua may chay Server, duoc them vao SAN cua chung chi)
setlocal
if "%CHAT_CERT_PASSWORD%"=="" (echo Hay dat bien moi truong CHAT_CERT_PASSWORD ^(^>= 6 ky tu^) & exit /b 1)
set "SAN=DNS:localhost,IP:127.0.0.1"
if not "%~1"=="" (
  echo %~1| findstr /r "^[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*$" >nul || (echo IP LAN khong hop le: %~1 & exit /b 1)
  set "SAN=%SAN%,IP:%~1"
)
cd /d "%~dp0.."
if not exist server\certs mkdir server\certs
if not exist client\certs mkdir client\certs
del /q server\certs\server.p12 client\certs\server.crt 2>nul

keytool -genkeypair -alias zalochat -keyalg RSA -keysize 2048 -sigalg SHA256withRSA -validity 365 ^
  -dname "CN=localhost, O=ZaloChat, C=VN" -ext "SAN=%SAN%" ^
  -storetype PKCS12 -keystore server\certs\server.p12 -storepass:env CHAT_CERT_PASSWORD || exit /b 1

keytool -exportcert -alias zalochat -rfc ^
  -keystore server\certs\server.p12 -storepass:env CHAT_CERT_PASSWORD -file client\certs\server.crt || exit /b 1

echo OK: SAN=%SAN%
echo OK: server\certs\server.p12 ^(khong commit^) + client\certs\server.crt
