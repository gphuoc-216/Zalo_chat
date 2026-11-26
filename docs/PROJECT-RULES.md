# Project Rules & Guardrails — ZaloChat Java

Tài liệu này quy định rõ những gì AI Coding Agent **ĐƯỢC PHÉP LÀM** và **TUYỆT ĐỐI CẤM LÀM** trong suốt quá trình viết code.

---

## 1. Quy tắc BẮT BUỘC (DOs)

### A. Kiến trúc & Phạm vi
- Tuân thủ đúng cấu trúc 3 module Maven: `shared`, `server`, `client` trong `docs/ARCHITECTURE.md`.
- Mọi thay đổi gói tin JSON/Binary hoặc schema DB phải khớp 100% với `docs/API-CONTRACTS.md` và `docs/DATA-SCHEMA.md`.
- Mọi thư viện thêm vào `pom.xml` phải là thư viện Java phổ biến, tương thích Java 17 LTS (`jackson-databind`, `jbcrypt`, `HikariCP`, `mysql-connector-j`, `jakarta.mail` hoặc SMTP socket thuần, `javafx-controls`/`javafx-fxml`/`javafx-media`, `slf4j-simple`, `junit-jupiter`).

### B. Bảo mật (Security)
- Bắt buộc dùng `TLSv1.2` / `TLSv1.3` cho cả Port 5000 và Port 5001.
- Bắt buộc băm mật khẩu và OTP bằng `BCrypt` (cost factor 12).
- Bắt buộc kiểm tra `session.isAuthenticated()` trước khi xử lý bất kỳ gói tin chat/group/media/history nào.
- Bắt buộc lấy `senderId` từ `ClientSession.getUserId()`, **KHÔNG** lấy từ payload Client.
- Bắt buộc dùng `PreparedStatement` có tham số `?` cho 100% câu lệnh SQL.
- Bắt buộc kiểm tra quyền thành viên `conversation_members` trước khi đọc lịch sử, gửi tin nhóm, thả reaction hoặc tải file đính kèm (chống IDOR).
- Bắt buộc đọc mật khẩu Keystore (`CHAT_CERT_PASSWORD`), mật khẩu MySQL (`DB_PASSWORD`), SMTP App Password (`SMTP_APP_PASSWORD`) và HMAC Secret (`TRANSFER_TOKEN_SECRET`) từ **biến môi trường** hoặc file config nằm trong `.gitignore`.

### C. Mạng & Đa luồng (Networking & Concurrency)
- Mọi `InputStreamReader` / `OutputStreamWriter` / `String.getBytes()` bắt buộc chỉ định rõ `StandardCharsets.UTF_8` (riêng lệnh SMTP/POP3 thuần dùng `US_ASCII` hoặc `UTF_8` đúng chuẩn).
- Mọi thao tác ghi lên `SSLSocket` của một `ClientSession` bắt buộc được bảo vệ bởi `sendLock` (`ReentrantLock`) trong `try { ... } finally { sendLock.unlock(); }`.
- Mọi thao tác dọn dẹp Client ngắt kết nối bắt buộc idempotent bằng `AtomicBoolean cleanedUp`.
- Mọi kết nối JDBC (`Connection`, `PreparedStatement`, `ResultSet`) và luồng File/Socket bắt buộc đóng bằng `try-with-resources` hoặc `finally`.
- Khi upload/download file trên Port 5001, bắt buộc dùng buffer cố định `new byte[65536]` (64 KB) và kiểm tra `SHA-256`.
- Sử dụng `java.time.Instant` và `java.time.format.DateTimeFormatter` (thread-safe).

### D. Giao diện JavaFX (UI)
- Mọi thao tác gọi mạng, ghi âm, đọc/ghi file lớn, băm SHA-256 bắt buộc chạy trên background thread (`ExecutorService` / JavaFX `Task`).
- Mọi thao tác cập nhật Node JavaFX từ background thread bắt buộc bọc trong `Platform.runLater(...)`.
- Bắt buộc gọi `mediaPlayer.stop()` và `mediaPlayer.dispose()` khi đóng cửa sổ phát Video/Audio; gọi `targetDataLine.stop(); targetDataLine.close();` trong `finally` khi dừng ghi âm.

---

## 2. Quy tắc TUYỆT ĐỐI CẤM (DON'Ts)
- **CẤM** chuyển sang Spring Boot, WebSocket, REST API, Hibernate/JPA hoặc Web HTML/JS.
- **CẤM** dùng `TrustManager` bỏ qua kiểm tra chứng chỉ (`TrustAll` / trả về rỗng trong `checkServerTrusted`) trên Client.
- **CẤM** copy `server.p12` hoặc Private Key vào thư mục `client/` hoặc commit lên Git.
- **CẤM** hard-code mật khẩu DB, mật khẩu Keystore, SMTP App Password trong mã nguồn Java.
- **CẤM** ghi `password`, `otp`, `transferToken` hoặc nội dung tin nhắn nhạy cảm vào console/file log.
- **CẤM** mã hóa File/Image/Video/Sound sang Base64 để gửi qua kênh JSON Port 5000.
- **CẤM** đọc toàn bộ file lớn vào RAM bằng `Files.readAllBytes()` trên Port 5001 (phải stream chunk 64 KB).
- **CẤM** nối chuỗi trực tiếp vào câu SQL (nguy cơ SQL Injection).
- **CẤM** dùng `SimpleDateFormat` (không thread-safe) hoặc tin vào `System.currentTimeMillis()` của Client khi lưu thời gian tin nhắn.
- **CẤM** dùng `LIMIT/OFFSET` để phân trang lịch sử chat (bắt buộc Cursor `message_id < ?`).
- **CẤM** gọi blocking I/O (`socket.connect`, `readLine`, `Files.copy`) trực tiếp trên JavaFX Application Thread.
- **CẤM** dùng `originalName` từ Client để tạo đường dẫn lưu file trên đĩa Server (nguy cơ Path Traversal).
- **CẤM** nuốt ngoại lệ im lặng (`catch (Exception e) {}`) mà không log hoặc xử lý đóng tài nguyên.

---

## 3. Tiêu chuẩn hoàn thành (Definition of Done — DoD)
Một tính năng/Milestone chỉ được coi là **HOÀN THÀNH** khi đạt đủ 5 điều kiện:
1. `mvn clean compile` biên dịch thành công không có lỗi ở cả 3 module (`shared`, `server`, `client`).
2. Các Unit Test / Integration Test liên quan (`mvn test`) chạy PASS.
3. Không vi phạm bất kỳ mục nào trong phần **CẤM** ở trên.
4. Các kịch bản lỗi chính (edge cases trong `docs/API-CONTRACTS.md`) đã được xử lý và trả đúng `ErrorCode`.
5. Đã cập nhật trạng thái hoàn thành vào `docs/CHANGELOG.md`.