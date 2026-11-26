# Architecture Decision Records (ADRs) — ZaloChat Java

Các quyết định kỹ thuật trong file này đã được chốt dựa trên giáo trình môn Lập trình mạng và bảng tiêu chí chấm điểm. **AI Coding Agent KHÔNG ĐƯỢC tự ý thay đổi** trừ khi chủ dự án yêu cầu rõ ràng và ghi nhận ADR mới.

---

### ADR-001: Chọn JavaFX 17+ Desktop Application thay vì Web Frontend
- **Bối cảnh:** Đề bài môn Lập trình mạng yêu cầu lập trình trực tiếp với `SSLServerSocket`, `SSLSocket`, `DatagramSocket` (UDP P2P/Broadcast) và `MulticastSocket` (UDP Multicast).
- **Quyết định:** Xây dựng Client bằng **JavaFX 17+**.
- **Lý do:** Trình duyệt web bị sandbox không mở được raw TCP/UDP socket; JavaFX chạy native trên JVM, dùng chung module `shared` với Server, có sẵn `MediaPlayer` (Video/Audio) và truy cập trực tiếp `javax.sound.sampled` để ghi âm micro.

### ADR-002: Kiến trúc Dual-Channel TCP TLS (Port 5000 Control + Port 5001 Binary)
- **Bối cảnh:** Ứng dụng phải truyền cả tin nhắn chat real-time lẫn File (50 MB), Image (15 MB), Video (100 MB), Sound (20 MB).
- **Quyết định:** Tách Port `5000` (NDJSON text chat <= 64 KB) và Port `5001` (Binary streaming chunk 64 KB + SHA-256).
- **Lý do:** Tránh hiện tượng Head-of-Line Blocking làm đơ chat khi gửi video; tránh phình 33% dung lượng và OOM RAM do mã hóa Base64 nhét vào JSON.

### ADR-003: Server Authoritative UTC Timestamp (`BIGINT`) & Cursor Pagination
- **Bối cảnh:** Đồng hồ các máy Client có thể sai lệch múi giờ hoặc bị chỉnh tay; lịch sử chat cần cuộn mượt khi có tin nhắn mới đến đồng thời.
- **Quyết định:** Mọi timestamp nghiệp vụ do Server sinh bằng `Instant.now().toEpochMilli()` (lưu `BIGINT` UTC). Phân trang lịch sử bằng Cursor (`message_id < beforeMessageId`), cấm dùng `LIMIT/OFFSET`.
- **Lý do:** Thứ tự tin nhắn tất định theo `message_id`, không lệch trang khi có tin mới, Client tự chuyển về `ZoneId.systemDefault()` và bù `clockOffsetMs`.

### ADR-004: Zero-Trust Sender Identification & Monotonic Message State
- **Bối cảnh:** Ngăn chặn giả mạo người gửi (Sender Spoofing) và lỗi đảo ngược trạng thái tin nhắn khi gói `DELIVERED` đến sau gói `READ`.
- **Quyết định:** Server luôn lấy `senderId = session.getUserId()`, bỏ qua `senderId` từ JSON Client. SQL cập nhật `message_receipts` luôn kiểm tra trạng thái hiện tại để chỉ tiến một chiều `SENT → DELIVERED → READ`.

### ADR-005: End-to-End `utf8mb4` cho Emoji 4-Byte + Fallback Icon cục bộ
- **Bối cảnh:** MySQL `utf8` (3-byte) sẽ ném lỗi `Incorrect string value` khi lưu Emoji 4-byte (`😂`, `🔥`).
- **Quyết định:** Thiết lập `utf8mb4` ở Database, Table, JDBC URL và `SET NAMES utf8mb4`; dùng `StandardCharsets.UTF_8` ở mọi Stream; hỗ trợ fallback Twemoji PNG trên UI JavaFX nếu font HĐH cũ.

### ADR-006: Sử dụng JDBC thuần + HikariCP + DAO Pattern (Không dùng Hibernate/Spring)
- **Bối cảnh:** Slide Bài 3 yêu cầu rõ kết nối MySQL bằng JDBC (`DriverManager`/`PreparedStatement`/`ResultSet`) và kiến trúc Model–DAO.
- **Quyết định:** Dùng `mysql-connector-j` + `HikariCP` + các lớp `*DAO.java` viết SQL tường minh bằng `PreparedStatement`.
- **Lý do:** Đúng chuẩn chấm điểm giáo trình, nhẹ, kiểm soát chặt Transaction (`SELECT ... FOR UPDATE`, `INSERT IGNORE`, batch insert) và dễ debug.

### ADR-007: Kiến trúc Hybrid cho P2P và Group (Server TCP + LAN UDP)
- **Bối cảnh:** Ứng dụng giống Zalo cần hoạt động có lịch sử/offline qua Server TCP, nhưng slide Chương 8, 9, 10 lại yêu cầu UDP P2P, UDP Broadcast Discovery và UDP Multicast.
- **Quyết định:** Cài đặt đầy đủ TCP Secure Relay làm chế độ chính (P2P + Group lưu MySQL), đồng thời tích hợp tab **Mạng LAN** chạy độc lập bằng UDP Broadcast (7000), UDP Unicast P2P (6000+) và UDP Multicast (`239.1.1.1:8000`, `TTL=1`).