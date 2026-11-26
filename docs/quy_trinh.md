# Quy Trình Làm Việc & Lộ Trình Triển Khai (Vibe Coding Workflow)

Tài liệu này hướng dẫn **từng bước làm việc** cho Claude Code / Antigravity trong mỗi phiên code để đảm bảo code đi đúng hướng, không bị loạn kiến trúc và dễ kiểm thử theo từng chặng.

---

## 1. Quy trình bắt buộc cho MỖI phiên làm việc (5 Bước)

1. **Bước 1 — Đọc trạng thái & ngữ cảnh (Orient):**
   - Đọc `docs/CHANGELOG.md` để biết dự án đang ở Milestone nào, file nào đã có.
   - Đọc phần tương ứng trong `docs/PROJECT-RULES.md`, `docs/API-CONTRACTS.md`, `docs/DATA-SCHEMA.md`.
2. **Bước 2 — Lập kế hoạch ngắn trước khi code (Plan):**
   - Liệt kê danh sách các file sẽ tạo mới hoặc chỉnh sửa trong phạm vi Milestone hiện tại.
   - Không sửa code ngoài phạm vi Milestone nếu không thực sự cần thiết.
3. **Bước 3 — Triển khai theo thứ tự phụ thuộc (Implement):**
   - Luôn code theo chiều từ lõi ra ngoài: `shared` (DTO/Protocol/Util) → `server/dao` → `server/service` → `server/network` → `client/network` → `client/ui`.
4. **Bước 4 — Biên dịch & Tự kiểm thử (Verify):**
   - Chạy `mvn clean compile` và `mvn test`.
   - Đối chiếu checklist kiểm thử của Milestone bên dưới; nếu phát sinh lỗi, tự sửa triệt để trước khi báo xong.
5. **Bước 5 — Cập nhật tài liệu (Record):**
   - Cập nhật mục đã làm xong vào `docs/CHANGELOG.md`.
   - Nếu có thay đổi kiến trúc hoặc contract mới được chủ dự án duyệt, cập nhật đồng bộ `docs/DECISIONS.md` / `docs/API-CONTRACTS.md`.

---

## 2. Lộ trình 6 Milestone (Triển khai tuần tự — KHÔNG nhảy cóc)

### Milestone 1: Foundation, Database & TLS Certificates
**Mục tiêu:** Khung dự án Maven 3 module biên dịch sạch, kết nối MySQL `utf8mb4`, sinh và nạp thành công cặp chứng chỉ TLS.
- **Công việc:**
  - Tạo Parent `pom.xml` và 3 module `shared`, `server`, `client`.
  - Tạo script SQL `database/schema.sql` (8 bảng chuẩn `utf8mb4` từ `docs/DATA-SCHEMA.md`) và script tạo chứng chỉ `scripts/gen-certs.sh` / `.bat` bằng `keytool` (tạo `server.p12` có SAN `DNS:localhost,IP:127.0.0.1` và xuất `server.crt`).
  - Trong `shared`: code `Packet`, `PacketType`, `ErrorCode`, `BinaryHeader`, các Model/DTO, `JsonUtil`, `HashUtil`, `TimeUtil`, `MagicBytesUtil`.
  - Trong `server/config`: code `ServerConfig`, `DbPool` (HikariCP), `SslContextFactory` (chỉ bật TLS 1.2/1.3).
  - Tạo `.gitignore` loại trừ `*.p12`, `*.key`, `.env`, `storage/`, `target/`.
- **Kiểm thử nghiệm thu M1:**
  - `mvn clean compile` PASS.
  - Test kết nối MySQL chèn và đọc lại chuỗi Emoji 4-byte (`"Test 😂🔥"`) thành công.
  - Test nạp `server.p12` trên Server và `server.crt` trên Custom TrustStore của Client thành công.

---

### Milestone 2: Secure Control Server, Auth (BCrypt) & SMTP OTP (F01)
**Mục tiêu:** Đăng ký tài khoản có gửi OTP qua Email, xác thực OTP, đăng nhập an toàn qua TLS 1.2/1.3.
- **Công việc:**
  - `server/dao`: `UserDAO`, `OtpDAO` (có `SELECT ... FOR UPDATE`).
  - `server/service`: `MailOtpService` (SMTP Port 587 STARTTLS + AUTH LOGIN Base64 + Exponential Backoff Retry max 4 lần, hỗ trợ chế độ dev-log nếu chưa cấu hình SMTP thật khi test local), `AuthService` (BCrypt cost 12, Rate Limiter 5 lần/5 phút, HMAC `transferToken`, kick phiên cũ khi login trùng).
  - `server/network`: `ClientSession` (có `ReentrantLock sendLock`, `AtomicBoolean cleanedUp`), `ControlServer` (Port 5000 TLS, State Gate chặn gói tin chưa `AUTHENTICATED`).
  - `client/network`: `TlsControlClient` (1 Read Thread + 1 Write lock, Custom TrustStore validate CN/SAN).
  - `client/ui`: Màn hình Đăng nhập, Đăng ký và Nhập OTP trên JavaFX.
- **Kiểm thử nghiệm thu M2:**
  - Kết nối plain TCP vào Port 5000 bị đóng ngay (`SSLHandshakeException`).
  - Gửi `P2P_MSG_SEND` trước khi login nhận `ERR_AUTH_001`.
  - Đăng ký → nhận OTP → xác thực → đăng nhập thành công; sai mật khẩu 6 lần bị khóa (`ERR_AUTH_003`).
  - Đăng nhập cùng 1 user trên 2 cửa sổ Client: cửa sổ 1 nhận `FORCE_LOGOUT` và thoát ra màn hình Login.

---

### Milestone 3: Chat Core — P2P, Group, History, Emoji, Time & Sender (F02, F03, F05, F06, F11, F12)
**Mục tiêu:** Ứng dụng chat giống Zalo chạy mượt cho cả P2P và Group, có đầy đủ lịch sử, tìm kiếm, emoji/reaction, giờ chuẩn Server và định danh người gửi.
- **Công việc:**
  - `server/dao`: `ConversationDAO` (`INSERT IGNORE` cho `p2p_pair_key`), `MessageDAO` (idempotent `client_msg_id`, Cursor Pagination, Fulltext Search, Reaction toggle), `ReceiptDAO`.
  - `server/service`: `ChatService`, `GroupService` (`groupMembersCache`, snapshot fan-out async, chuyển quyền Owner khi rời nhóm), `userProfileCache`.
  - `client/ui`: `ChatMainController` (Sidebar danh sách hội thoại + tìm user + nút tạo nhóm; Khung chat chính phân biệt bubble trái/phải, Avatar initials, tên người gửi trong nhóm, Date Divider, tooltip thời gian đầy đủ, `EmojiPickerPane`, chuột phải thả Reaction, cuộn lên tải thêm lịch sử, ô tìm kiếm tin nhắn, cập nhật Profile).
- **Kiểm thử nghiệm thu M3:**
  - Mở 3 Client (An, Bình, Chi): chat P2P (An ↔ Bình), tạo nhóm 3 người và chat nhóm đồng thời.
  - Gửi Emoji 4-byte + thả/gỡ Reaction đồng bộ cả 3 màn hình; tắt app mở lại thấy nguyên lịch sử.
  - Test gửi tin cho user đang Offline → user đó đăng nhập lại thấy đủ tin + số unread.
  - Test chèn `"senderId": 999` vào gói JSON: Server vẫn lưu và hiển thị đúng người gửi thật.

---

### Milestone 4: Presence, Typing, Heartbeat & Read Receipts (F10)
**Mục tiêu:** Chấm xanh Online/Offline chính xác (kể cả khi mất mạng đột ngột), hiện "Đang soạn tin..." và trạng thái `Đã gửi` / `Đã nhận` / `Đã xem`.
- **Công việc:**
  - `server/service`: `PresenceService`, `HeartbeatScanner` (quét mỗi 10s, ngắt phiên quá 45s không có `PING`).
  - Cập nhật `ReceiptDAO` chạy câu SQL monotonic (`SENT → DELIVERED → READ`).
  - `client/network`: Heartbeat `PING` mỗi 15s, Auto-Reconnect Exponential Backoff (`2s, 4s, 8s, max 30s`) + đồng bộ lại tin lỡ sau khi kết nối lại.
  - `client/ui`: Chấm Online/Offline + `lastSeenAt` tương đối, dòng "Đang soạn tin..." (throttle 3s, auto-hide sau 5s), nhãn `Đang gửi` / `Đã gửi` / `Đã nhận` / `Đã xem`.
- **Kiểm thử nghiệm thu M4:**
  - Tắt nóng 1 Client (kill process): sau <= 45s các Client khác thấy đối phương chuyển `OFFLINE` kèm thời gian truy cập gần nhất.
  - Gửi `DELIVERED` trễ hơn `READ` không làm trạng thái bị lùi về `DELIVERED`.

---

### Milestone 5: Binary Media Server — File, Image, Video & Sound (F04, F07, F08, F09)
**Mục tiêu:** Truyền tải và hiển thị đầy đủ 4 loại phương tiện qua kênh TLS Port 5001 không làm nghẽn kênh chat.
- **Công việc:**
  - `server/dao`: `AttachmentDAO`.
  - `server/service`: `MediaService` (cấp `attachmentId` pending, verify `transferToken` + membership, sinh thumbnail 320px bằng `ImageIO`/`Graphics2D`, chặn Image Bomb > 10000x10000px, dọn file orphan mỗi 30 phút).
  - `server/network`: `BinaryMediaServer` (Port 5001 TLS, frame `ZLCH`, chunk 64 KB, SHA-256, `RandomAccessFile.seek(offset)` resume download, `Semaphore(8)` cho Video > 20 MB).
  - `client/media`: `TlsBinaryClient`, `LocalMediaCache`, `AudioRecorder` (`TargetDataLine` 16kHz Mono WAV), `AudioPlaybackManager`, `VideoPlayerHelper` (JavaFX `MediaPlayer` + fallback `Desktop.open`).
  - `client/ui`: Nút đính kèm File/Image/Video, dán ảnh Ctrl+V, nút Micro ghi âm + sóng âm, ProgressBar upload/download, Lightbox xem ảnh gốc, trình phát Video & Voice Message inline.
- **Kiểm thử nghiệm thu M5:**
  - Upload file 30 MB + chat text song song: tin text vẫn đi tức thì.
  - Gửi ảnh PNG/JPG hiển thị thumbnail inline → bấm phóng to tải ảnh gốc; gửi file `.exe` đổi tên `.png` bị chặn `ERR_MEDIA_001`.
  - Gửi video `.mp4` bấm Play phát được âm thanh + hình ảnh ngay trong app.
  - Ghi âm giọng nói 5 giây gửi đi → máy nhận bấm Play nghe rõ; bấm ghi < 500ms tự hủy.
  - User ngoài nhóm thử tải `attachmentId` nhận `ERR_CHAT_001`.

---

### Milestone 6: LAN UDP Discovery, Direct P2P & Multicast Room (Chương 8, 9, 10)
**Mục tiêu:** Hoàn thiện tab **Mạng LAN** chạy không cần Server trung tâm để lấy trọn điểm kiến thức UDP trong giáo trình.
- **Công việc:**
  - `client/network`:
    - `UdpLanDiscovery` (`DatagramSocket(7000)`, `setBroadcast(true)`, gửi `DISCOVER_CHAT`, nhận phản hồi `CHAT_PEER`, lọc gói của chính mình, cooldown 3s).
    - `UdpP2pChat` (`DatagramSocket(localPort)`, 1 thread nhận liên tục + 1 luồng gửi `DatagramPacket` JSON kèm `seq`).
    - `UdpMulticastRoom` (`MulticastSocket(8000)`, `setReuseAddress(true)`, `joinGroup("239.1.1.1")`, `setTimeToLive(1)`, `leaveGroup` + `close()` trong `finally`).
  - `client/ui`: `LanChatController` (Tab "Mạng LAN": nút Quét Peer quanh đây, danh sách Peer tìm thấy, khung Chat UDP P2P trực tiếp, khung Phòng Chat Multicast `239.1.1.1:8000` có nút Tham gia / Rời phòng).
- **Kiểm thử nghiệm thu M6:**
  - Tắt Server trung tâm: mở 2–3 Client trên cùng máy/LAN (dùng các `localUdpPort` khác nhau như 6001, 6002), quét thấy nhau và chat P2P UDP thành công.
  - 2 Client join Multicast `239.1.1.1:8000`, 1 Client không join: tin nhắn chỉ hiện ở 2 Client đã join.