#!/usr/bin/env bash
# Sinh server/certs/server.p12 (private key, CHỈ ở server) và client/certs/server.crt (public cert cho TrustStore client).
# Dùng: CHAT_CERT_PASSWORD='mat-khau-keystore' ./scripts/gen-certs.sh [IP-LAN]
# Demo 2 máy: ./scripts/gen-certs.sh 192.168.1.10  (IP LAN của máy chạy Server, được thêm vào SAN)
set -euo pipefail
: "${CHAT_CERT_PASSWORD:?Hãy đặt biến môi trường CHAT_CERT_PASSWORD (>= 6 ký tự)}"
SAN="DNS:localhost,IP:127.0.0.1"
if [ -n "${1:-}" ]; then
  [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "IP LAN không hợp lệ: $1" >&2; exit 1; }
  SAN="$SAN,IP:$1"
fi
cd "$(dirname "$0")/.."
mkdir -p server/certs client/certs
rm -f server/certs/server.p12 client/certs/server.crt

keytool -genkeypair -alias zalochat -keyalg RSA -keysize 2048 -sigalg SHA256withRSA -validity 365 \
  -dname "CN=localhost, O=ZaloChat, C=VN" -ext "SAN=$SAN" \
  -storetype PKCS12 -keystore server/certs/server.p12 -storepass:env CHAT_CERT_PASSWORD

keytool -exportcert -alias zalochat -rfc \
  -keystore server/certs/server.p12 -storepass:env CHAT_CERT_PASSWORD -file client/certs/server.crt

echo "SAN=$SAN"
echo "OK: server/certs/server.p12 (không commit) + client/certs/server.crt"
