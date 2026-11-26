# ZaloChat Java

Ứng dụng chat kiểu Zalo cho môn Lập trình mạng: **Java 17 + JavaFX 17**, TCP/TLS thuần (cổng 5000 điều khiển NDJSON, 5001 truyền media nhị phân), UDP LAN (7000 / 6000-6999 / 239.1.1.1:8000), MySQL 8.0 qua JDBC + HikariCP. Chi tiết thiết kế nằm trong `docs/` (bắt đầu từ `docs/CHANGELOG.md`).

## 1. Yêu cầu môi trường
- JDK 17, Maven 3.9+, MySQL 8.0 (`utf8mb4_unicode_ci`), `keytool` (đi kèm JDK).
- Windows PowerShell. `scripts/load-env.ps1` đặt `JAVA_HOME`, `MAVEN_HOME`, `DB_*`, `CHAT_CERT_PASSWORD`, `TRANSFER_TOKEN_SECRET`, `SMTP_*` cho phiên hiện tại. **File này chứa bí mật, đã nằm trong `.gitignore`, không commit.**
- Lần đầu: chạy `database/schema.sql` trên MySQL để tạo schema `zalochat`.

## 2. Bật / tắt MySQL
```powershell
D:\mysql\start-mysql.bat   # bật (scripts\run-server.ps1 tự bật nếu cổng 3306 chưa mở)
D:\mysql\stop-mysql.bat    # tắt
```

## 3. Gmail App Password và `scripts/load-env.ps1`
1. Bật **Xác minh 2 bước** cho tài khoản Google: https://myaccount.google.com/security
2. Vào https://myaccount.google.com/apppasswords → tạo mật khẩu ứng dụng (tên tùy ý, vd. `ZaloChat`) → Google cho **16 ký tự** (bỏ dấu cách khi dán).
3. Mở `scripts/load-env.ps1` và điền (KHÔNG dùng mật khẩu Gmail thường):
```powershell
$env:MAIL_DEV_LOG  = "false"
$env:SMTP_HOST     = "smtp.gmail.com"
$env:SMTP_PORT     = "587"            # 587 = STARTTLS, 465 = SMTPS
$env:SMTP_USER     = "ten@gmail.com"
$env:SMTP_PASSWORD = "<app-password-16-ky-tu>"
$env:SMTP_FROM     = "ten@gmail.com"
```
4. Thử gửi 1 email thật (không chạy trong `mvn test`, không in mật khẩu):
```powershell
.\scripts\smtp-check.ps1                    # gửi cho chính SMTP_USER
.\scripts\smtp-check.ps1 ban@gmail.com      # gửi cho người khác
```
`535` = sai App Password / chưa bật 2FA. Không thấy thư → xem mục Spam. Muốn bỏ qua mail khi dev: `MAIL_DEV_LOG=true` và để trống `SMTP_HOST` (OTP in ra console của Server).

## 4. Chứng chỉ TLS
```powershell
. .\scripts\load-env.ps1
.\scripts\gen-certs.bat                 # 1 máy: SAN = localhost, 127.0.0.1
.\scripts\gen-certs.bat 192.168.1.10    # 2 máy LAN: thêm IP LAN của máy chạy Server vào SAN
```
Sinh `server/certs/server.p12` (khóa riêng, **chỉ ở máy Server**) và `client/certs/server.crt` (chứng chỉ công khai). Demo 2 máy: sau khi sinh, **chép `client/certs/server.crt` sang máy Client** (đặt cùng đường dẫn). Client chỉ tin đúng chứng chỉ này và kiểm tra hostname/IP theo SAN, nên IP trong lệnh phải là IP mà Client sẽ dùng để kết nối. Bản Linux/macOS: `./scripts/gen-certs.sh [IP-LAN]`.

## 5. Chạy
| Việc | Lệnh |
| :--- | :--- |
| Build + test | `. .\scripts\load-env.ps1; mvn clean test` (MySQL phải đang chạy) |
| Server (5000 + 5001) | `.\scripts\run-server.ps1` |
| Client cùng máy | `.\scripts\run-client.ps1` (mở thêm cửa sổ để thử 2 người) |
| Client máy khác trong LAN | `.\scripts\run-client.ps1 -ServerHost 192.168.1.10` |

Demo 2 máy: cùng mạng LAN/Wi-Fi (đặt mạng là *Private*), cho Java qua Windows Firewall với TCP 5000, 5001 và UDP 7000, 6000-6999, 8000. UDP LAN (Tìm bạn quanh đây, Chat UDP, Multicast) vẫn cần đăng nhập Server một lần để vào app.

## 5b. Chạy Server bằng Docker (tùy chọn)
Docker **chỉ dùng cho Server + MySQL** (đỡ phải cài MySQL). Client là app JavaFX desktop nên luôn chạy trực tiếp trên máy (`run-client.ps1`), không đưa vào Docker.
```bash
cp .env.example .env                       # rồi sửa mật khẩu trong .env
CHAT_CERT_PASSWORD=<giống trong .env> ./scripts/gen-certs.sh [IP-LAN]   # hoặc gen-certs.bat trên Windows
docker compose up -d --build               # MySQL tự nạp database/schema.sql ở lần đầu
docker compose logs -f server              # xem log (OTP hiện ở đây khi MAIL_DEV_LOG=true)
```
Client trỏ tới máy chạy Docker bằng `-ServerHost <IP>` (IP phải nằm trong SAN của chứng chỉ). `server.p12` được mount lúc chạy, không nằm trong image. Dừng: `docker compose down` (thêm `-v` để xóa cả dữ liệu).

## 6. Ánh xạ 11 hạng mục chấm điểm
| # | Hạng mục | Điểm | Chức năng | Nơi trong app |
| :-: | :--- | :-: | :-: | :--- |
| 1 | P2P | 0.5 | F02 | Chat 1-1 qua Server (lưu DB, offline) + nút **Mạng LAN (UDP)**: Tìm bạn quanh đây (Broadcast 7000) và chat UDP Unicast |
| 2 | Group | 0.5 | F03 | Tạo nhóm / thêm / xóa / rời, Owner-Member, broadcast TCP; tab **Phòng nhóm (UDP Multicast)** |
| 3 | File | 0.5 | F04 | Nút 📎, ≤ 50 MB, cổng 5001, chunk 64 KB, SHA-256, resume |
| 4 | Emoji | 0.5 | F05 | Emoji picker, shortcode, emoji lớn, Reaction 👍❤️😂😮😢😡 |
| 5 | History | 0.5 | F06 | Danh sách hội thoại + chưa đọc, tải lịch sử Cursor, tìm kiếm tin |
| 6 | Image | 0.25 | F07 | Nút 🖼 hoặc Ctrl+V, thumbnail 320 px, Lightbox |
| 7 | Video | 0.25 | F08 | Nút 🎬, MP4 ≤ 100 MB, phát bằng JavaFX `MediaPlayer` |
| 8 | Sound | 0.25 | F09 | Nút 🎤 ghi âm (tối đa 5 phút) hoặc 🎵 gửi .wav/.mp3 |
| 9 | State | 0.5 | F10 | Online/Offline + "Truy cập N phút trước", đang soạn tin, Đang gửi → Đã gửi → Đã nhận → Đã xem |
| 10 | Time | 0.5 | F11 | Giờ do Server sinh (UTC), HH:mm, ngăn cách ngày, tooltip giờ đầy đủ |
| 11 | Sender | 0.25 | F12 | Bong bóng phải/trái, avatar + tên người gửi trong nhóm, đổi hồ sơ real-time |

Nền tảng (không tính điểm riêng): **F01** TLS 1.2/1.3, Đăng ký + OTP qua SMTP, BCrypt cost 12. Yêu cầu nghiệp vụ đầy đủ: `docs/PRD.md`.
