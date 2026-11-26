# Product Requirements Document (PRD) — ZaloChat Java

## 1. Tổng quan sản phẩm
**ZaloChat Java** là ứng dụng nhắn tin thời gian thực (giống Zalo) được xây dựng bằng **Java 17 + JavaFX + Socket TCP/UDP + TLS + MySQL JDBC + SMTP**, tổng hợp toàn bộ kiến thức môn Lập trình mạng (SGU) thành một sản phẩm hoàn chỉnh đáp ứng 100% bảng tiêu chí chấm điểm cuối kỳ.

## 2. Ánh xạ yêu cầu với bảng điểm (Rubric Mapping)

| STT | Hạng mục Rubric | Trọng số | Mã chức năng | Phạm vi triển khai bắt buộc |
| :--- | :--- | :---: | :---: | :--- |
| 0 | Bảo mật, Auth & Mail (Nền tảng Slide) | Bắt buộc | **F01** | TLS 1.2/1.3 (`server.p12`/`server.crt`), Đăng ký + OTP Email qua SMTP, Đăng nhập BCrypt, chống brute-force |
| 1 | **P2P** | 0.5 / 2.5 | **F02** | Mode A: Chat 1-1 qua Server TLS (lưu DB, hỗ trợ offline). Mode B: Tìm quanh đây UDP Broadcast (7000) + Chat UDP P2P trực tiếp |
| 2 | **Group** | 0.5 / 2.5 | **F03** | Mode chính: Tạo nhóm, thêm/xóa/rời nhóm, phân quyền Owner/Admin/Member, broadcast nhóm TCP. Mode LAN: Phòng chat UDP Multicast (`239.1.1.1:8000`) |
| 3 | **File** | 0.5 / 2.5 | **F04** | Upload/Download tài liệu (PDF, DOCX, ZIP, TXT...) <= 50 MB qua Port 5001, chunk 64 KB, kiểm tra SHA-256, hỗ trợ resume download |
| 4 | **Emoji** | 0.5 / 2.5 | **F05** | Emoji Picker + shortcode + inline Unicode 4-byte (`utf8mb4`), render to khi chỉ gửi 1–3 emoji, thả/gỡ Reaction (`👍❤️😂😮😢😡`) real-time |
| 5 | **History** | 0.5 / 2.5 | **F06** | Đồng bộ danh sách hội thoại + unread count, tải lịch sử phân trang Cursor (`beforeMessageId`, limit 30), tìm kiếm tin nhắn (Fulltext/LIKE) |
| 6 | **Image** | 0.25 / 1.25 | **F07** | Gửi ảnh JPEG/PNG/GIF/WebP <= 15 MB (chọn file hoặc dán Ctrl+V), Server tự sinh thumbnail 320px, hiển thị inline + Lightbox zoom ảnh gốc |
| 7 | **Video** | 0.25 / 1.25 | **F08** | Gửi video MP4 (H.264/AAC) <= 100 MB, thẻ card hiển thị poster + thời lượng + dung lượng, tải cache và phát trực tiếp trên JavaFX `MediaPlayer` |
| 8 | **Sound** | 0.25 / 1.25 | **F09** | Ghi âm Voice Message từ Micro (`TargetDataLine` 16kHz 16-bit Mono WAV, max 5 phút, min 500ms) hoặc gửi `.wav`/`.mp3` <= 20 MB, phát trực tiếp |
| 9 | **State** | 0.5 / 2.5 | **F10** | Presence `ONLINE`/`OFFLINE` + `lastSeenAt` (Heartbeat 15s, timeout 45s), `TYPING_START`/`STOP`, trạng thái tin nhắn `SENDING` → `SENT` → `DELIVERED` → `READ` |
| 10 | **Time** | 0.5 / 2.5 | **F11** | Server Authoritative UTC Epoch Millis, bù lệch đồng hồ (`clockOffsetMs`), hiển thị `HH:mm`, Date Divider ("Hôm nay"/"Hôm qua"/`dd/MM/yyyy`), tooltip giờ đầy đủ |
| 11 | **Sender** | 0.25 / 1.25 | **F12** | Zero-Trust định danh theo `ClientSession`, hiển thị bubble phải (Bạn) / trái (Đối phương + Avatar + Tên trong nhóm), cập nhật Profile đồng bộ real-time |

## 3. Tiêu chí nghiệm thu từng nhóm chức năng (Acceptance Criteria)

### F01 — TLS, Đăng ký SMTP OTP & Đăng nhập
- Kết nối plain TCP vào Port 5000 phải bị từ chối (`SSLHandshakeException`).
- Đăng ký tài khoản mới gửi được email HTML chứa OTP 6 số (TTL 5 phút, tối đa 3 lần nhập sai).
- Sai mật khẩu > 5 lần trong 5 phút bị khóa tạm 5 phút (`ERR_AUTH_003`).
- Đăng nhập cùng 1 tài khoản từ máy thứ 2 phải gửi `FORCE_LOGOUT` và đóng phiên cũ.

### F02 & F03 — Chat P2P & Group (TCP + LAN UDP)
- Gửi tin P2P cho user offline vẫn lưu MySQL và hiển thị khi user đó đăng nhập lại.
- Retry gửi tin với cùng `clientMsgId` không tạo bản ghi trùng lặp.
- Owner rời nhóm phải tự chuyển quyền Owner cho thành viên gia nhập sớm nhất.
- Tab **Mạng LAN** quét được máy khác qua UDP Broadcast `7000`, chat trực tiếp UDP Unicast và chat phòng nhóm UDP Multicast `239.1.1.1:8000`.

### F04, F07, F08, F09 — Hệ thống Media (File, Image, Video, Sound)
- Khi đang upload/download file 50 MB hoặc video 100 MB, việc nhắn tin text trên Port 5000 vẫn gửi/nhận tức thì không bị treo.
- File giả mạo phần mở rộng (`.exe` đổi tên thành `.png`) bị chặn bằng kiểm tra Magic Bytes (`ERR_MEDIA_001`).
- User không thuộc hội thoại không thể tải file của hội thoại đó (chống IDOR, trả `ERR_CHAT_001`).
- File tải về khớp 100% mã băm SHA-256.

### F05, F06, F10, F11, F12 — Trải nghiệm Chat chuẩn Zalo
- Emoji 4-byte (`😂❤️🔥`) lưu MySQL và hiển thị lại không bị biến thành `????`.
- Cuộn lên đầu khung chat tải thêm 30 tin cũ hơn bằng Cursor Pagination không bị trùng hay sót tin khi có tin mới đến cùng lúc.
- Rút mạng hoặc tắt nóng app Client: trong vòng tối đa 45 giây, đối phương thấy chuyển sang `OFFLINE` kèm `lastSeenAt`.
- Trạng thái tin nhắn chỉ tiến một chiều (`SENT` → `DELIVERED` → `READ`), không bao giờ lùi.
- Chỉnh đồng hồ máy Client sai lệch vẫn không làm sai thứ tự tin nhắn.
- Kẻ tấn công chèn `"senderId": 999` vào JSON gửi lên vẫn bị Server ghi đè bằng `session.getUserId()`.

## 4. Yêu cầu phi chức năng (Non-Functional Requirements)
- **Bảo mật:** Chỉ cho phép TLS 1.2 / TLS 1.3; mật khẩu và OTP băm bằng BCrypt (cost 12); tuyệt đối không log mật khẩu, OTP hay `transferToken`.
- **Hiệu năng & Ổn định:** Streaming media dùng buffer cố định 64 KB tránh OOM; cách ly slow consumer khi broadcast nhóm; cleanup socket idempotent không rò rỉ tài nguyên.
- **Đa luồng UI:** Mọi thao tác mạng và đọc/ghi file trên JavaFX chạy ở background thread; mọi cập nhật UI bọc trong `Platform.runLater()`.