# API & Network Protocol Contracts — ZaloChat Java

## 1. Kênh điều khiển & Chat (Port 5000 — TCP + TLS 1.2/1.3)

### 1.1 Framing chuẩn NDJSON
- Encoding bắt buộc: `UTF-8` (`StandardCharsets.UTF_8`).
- Mỗi thông điệp là **đúng 1 dòng JSON** kết thúc bằng `\n` (delimiter).
- Kích thước tối đa 1 dòng: **64 KB** (65,536 bytes). Vượt quá trả `ERR_CHAT_002`.
- Envelope chung cho mọi gói tin:
```json
{
  "requestId": "550e8400-e29b-41d4-a716-446655440000",
  "type": "PACKET_TYPE_ENUM",
  "timestamp": 1763991900123,
  "payload": {}
}
```
- Gói báo lỗi chuẩn (`ERROR`):
```json
{
  "requestId": "same-as-request-id",
  "type": "ERROR",
  "timestamp": 1763991900123,
  "payload": {
    "code": "ERR_AUTH_002",
    "message": "Tên đăng nhập hoặc mật khẩu không đúng"
  }
}
```

### 1.2 Danh mục `PacketType` & Payload chi tiết

#### A. Xác thực, OTP & Phiên (F01)
| Type | Hướng | Payload chính |
| :--- | :---: | :--- |
| `REGISTER_REQUEST` | C → S | `{ "username": "an_ng", "email": "an@gmail.com", "displayName": "Nguyen An", "password": "Secret@123" }` |
| `REGISTER_PENDING_OTP` | S → C | `{ "email": "an@gmail.com", "expiresInSec": 300 }` |
| `VERIFY_OTP_REQUEST` | C → S | `{ "email": "an@gmail.com", "otp": "482910" }` |
| `VERIFY_OTP_OK` | S → C | `{ "email": "an@gmail.com", "verified": true }` |
| `LOGIN_REQUEST` | C → S | `{ "username": "an_ng", "password": "Secret@123" }` |
| `LOGIN_RESULT` | S → C | `{ "success": true, "userId": 101, "username": "an_ng", "displayName": "Nguyen An", "avatarUrl": null, "serverTimeMs": 1763991900123, "transferToken": "hmac-token" }` |
| `FORCE_LOGOUT` | S → C | `{ "reason": "Tài khoản đã đăng nhập trên thiết bị khác" }` |
| `LOGOUT_REQUEST` | C → S | `{}` |
| `TOKEN_REFRESH_REQUEST` | C → S | `{}` (xin cấp `transferToken` mới trước khi hết 15 phút) |
| `TOKEN_REFRESH_RESULT` | S → C | `{ "transferToken": "new-hmac-token", "expiresAtMs": 1763992800000 }` |

#### B. Chat 1-1 P2P (F02) & Chat Nhóm (F03)
| Type | Hướng | Payload chính |
| :--- | :---: | :--- |
| `USER_SEARCH` | C → S | `{ "keyword": "binh" }` |
| `USER_SEARCH_RESULT` | S → C | `{ "users": [ { "userId": 205, "username": "binh_tr", "displayName": "Tran Binh", "avatarUrl": null, "status": "ONLINE", "lastSeenAt": 1763991900000 } ] }` |
| `P2P_MSG_SEND` | C → S | `{ "clientMsgId": "uuid-v4", "receiverId": 205, "msgType": "TEXT|IMAGE|VIDEO|SOUND|FILE", "content": "Chào bạn!", "attachmentId": null }` |
| `GROUP_CREATE` | C → S | `{ "name": "Nhom Do An LTM", "memberIds": [102, 103, 104] }` |
| `GROUP_CREATED` | S → C | `{ "conversationId": 55, "name": "Nhom Do An LTM", "ownerId": 101, "members": [...] }` |
| `GROUP_ADD_MEMBER` | C → S | `{ "conversationId": 55, "targetUserId": 105 }` |
| `GROUP_REMOVE_MEMBER` | C → S | `{ "conversationId": 55, "targetUserId": 105 }` |
| `GROUP_LEAVE` | C → S | `{ "conversationId": 55 }` |
| `GROUP_MEMBER_UPDATED` | S → C | `{ "conversationId": 55, "action": "ADD|REMOVE|LEAVE|OWNER_CHANGED", "targetUserId": 105, "newOwnerId": null }` |
| `GROUP_MSG_SEND` | C → S | `{ "clientMsgId": "uuid-v4", "conversationId": 55, "msgType": "TEXT|IMAGE|VIDEO|SOUND|FILE", "content": "...", "attachmentId": null }` |
| `MSG_ACK` | S → C | `{ "clientMsgId": "uuid-v4", "messageId": 9001, "conversationId": 12, "serverTimeMs": 1763992000100, "state": "SENT" }` |
| `P2P_MSG_RECEIVE` / `GROUP_MSG_RECEIVE` | S → C | `{ "messageId": 9001, "conversationId": 12, "sender": { "userId": 101, "username": "an_ng", "displayName": "Nguyen An", "avatarUrl": null }, "msgType": "TEXT", "content": "Chào bạn!", "attachment": null, "serverTimeMs": 1763992000100 }` |

#### C. Emoji Reactions (F05), Lịch sử & Tìm kiếm (F06), Media Init (F04/07/08/09)
| Type | Hướng | Payload chính |
| :--- | :---: | :--- |
| `MSG_REACTION_TOGGLE` | C → S | `{ "conversationId": 12, "messageId": 9001, "emojiCode": "❤️" }` (whitelist: `👍`, `❤️`, `😂`, `😮`, `😢`, `😡`) |
| `MSG_REACTION_UPDATED` | S → C | `{ "conversationId": 12, "messageId": 9001, "userId": 101, "emojiCode": "❤️", "action": "ADD|REMOVE", "summary": { "❤️": 3, "😂": 1 } }` |
| `CONV_LIST_FETCH` | C → S | `{}` |
| `CONV_LIST_RESULT` | S → C | `{ "conversations": [ { "conversationId": 12, "type": "P2P|GROUP", "name": "...", "unreadCount": 2, "updatedAt": 1763992000100, "lastMessage": {...}, "members": [...] } ] }` |
| `HISTORY_FETCH` | C → S | `{ "conversationId": 12, "beforeMessageId": null, "limit": 30 }` (Server ép `1 <= limit <= 50`) |
| `HISTORY_RESULT` | S → C | `{ "conversationId": 12, "hasMore": true, "nextCursorId": 9020, "messages": [ ... ] }` |
| `HISTORY_SEARCH` | C → S | `{ "conversationId": 12, "keyword": "họp nhóm", "limit": 20 }` |
| `HISTORY_SEARCH_RESULT` | S → C | `{ "conversationId": 12, "results": [ { "messageId": 9102, "snippet": "...", "serverTimeMs": 1763992100500 } ] }` |
| `MEDIA_INIT_UPLOAD` | C → S | `{ "conversationId": 12, "receiverId": null, "msgType": "FILE|IMAGE|VIDEO|SOUND", "originalName": "report.pdf", "mimeType": "application/pdf", "fileSizeBytes": 2450120, "sha256": "e3b0...", "durationMs": null, "width": null, "height": null }` |
| `MEDIA_UPLOAD_GRANTED` | S → C | `{ "attachmentId": "uuid-v4", "expiresAtMs": 1763992500000, "conversationId": 12 }` |
| *(ghi chú)* | | `receiverId` là trường **tùy chọn**: chỉ dùng khi hội thoại P2P chưa có `conversationId` (chưa nhắn tin nào) — gửi `conversationId: null` + `receiverId`, Server tự tìm/tạo hội thoại theo `p2p_pair_key` và trả `conversationId` trong `MEDIA_UPLOAD_GRANTED`. Có `conversationId` thì `receiverId` bị bỏ qua. `receiverId` = chính mình → `ERR_CHAT_002`; không tồn tại → `ERR_CHAT_003`. |

#### D. Trạng thái (F10) & Hồ sơ Người gửi (F12)
| Type | Hướng | Payload chính |
| :--- | :---: | :--- |
| `PING` / `PONG` | C ↔ S | `PING`: `{}` — `PONG`: `{ "serverTimeMs": 1763992600000 }` |
| `PRESENCE_UPDATE` | S → C | `{ "userId": 205, "status": "ONLINE|OFFLINE", "lastSeenAt": 1763992650000 }` |
| `TYPING_START` / `TYPING_STOP` | C → S | `{ "conversationId": 12 }` (Client throttle 3s) |
| `TYPING_INDICATOR` | S → C | `{ "conversationId": 12, "userId": 205, "displayName": "Tran Binh", "isTyping": true }` |
| `MSG_DELIVERED_ACK` | C → S | `{ "conversationId": 12, "messageId": 9001 }` |
| `MSG_READ_RECEIPT` | C → S | `{ "conversationId": 12, "lastReadMessageId": 9055 }` |
| `MSG_STATE_UPDATED` | S → C | `{ "conversationId": 12, "upToMessageId": 9055, "readerId": 205, "state": "DELIVERED|READ", "updatedAt": 1763992660000 }` |
| `PROFILE_UPDATE` | C → S | `{ "displayName": "Nguyen Van An", "avatarAttachmentId": "att-uuid" }` |
| `USER_PROFILE_UPDATED` | S → C | `{ "userId": 101, "displayName": "Nguyen Van An", "avatarUrl": "att-uuid" }` |

### 1.3 Cấu trúc đối tượng chuẩn nhúng trong Message
```json
{
  "attachment": {
    "attachmentId": "a1b2c3d4-...",
    "originalName": "demo.mp4",
    "mimeType": "video/mp4",
    "fileSizeBytes": 18450200,
    "sha256": "e3b0c442...",
    "hasThumbnail": true,
    "durationMs": 45200,
    "width": 1280,
    "height": 720
  }
}
```

---

## 2. Kênh truyền tải Media nhị phân (Port 5001 — TCP + TLS 1.2/1.3)

### 2.1 Cấu trúc Binary Frame
```text
+------------------+---------------+------------------------+----------------------+--------------------------+
| Magic (4 bytes)  | OpCode (1 B)  | HeaderLen (4 B BigEnd) | HeaderJSON (UTF-8)   | Raw Binary Stream        |
| 0x5A4C4348       | 0x01 / 0x02 / | int32 (<= 8192 bytes)  | UTF-8 JSON bytes     | fileSize bytes (64KB/ch) |
| ("ZLCH")         | 0x03          |                        |                      |                          |
+------------------+---------------+------------------------+----------------------+--------------------------+
```
- **OpCodes:**
  - `0x01` (`UPLOAD`): Client gửi header + stream đúng `fileSize` bytes → Server verify SHA-256 → Server trả 1 dòng JSON kết quả (`{"status":"UPLOAD_COMPLETE","attachmentId":"...","width":...,"height":...,"hasThumbnail":true}\n`) hoặc `{"status":"ERROR","code":"ERR_MEDIA_002","message":"..."}\n`.
  - `0x02` (`DOWNLOAD`): Client gửi header (`transferToken`, `attachmentId`, `offset` >= 0) → Server verify membership → Server trả 1 dòng JSON metadata (`{"status":"OK","remainingBytes":12345,"sha256":"..."}\n`) theo sau là đúng `remainingBytes` raw bytes.
  - `0x03` (`DOWNLOAD_THUMB`): Tương tự `0x02` nhưng tải bản thumbnail JPEG 320px.

### 2.2 Giới hạn dung lượng & định dạng Media
| Loại (`msgType`) | Dung lượng tối đa | MIME / Định dạng hợp lệ | Yêu cầu kiểm tra đặc biệt |
| :--- | :---: | :--- | :--- |
| `FILE` | 50 MB | Mọi tài liệu trừ blacklist (`.exe`, `.bat`, `.sh`, `.cmd`, `.msi`) | Lưu theo UUID, cấm path traversal |
| `IMAGE` | 15 MB | `image/jpeg`, `image/png`, `image/gif`, `image/webp` | Kiểm tra Magic Bytes + độ phân giải `<= 10000x10000px`, sinh thumb 320px JPEG q=0.75 |
| `VIDEO` | 100 MB | `video/mp4` (H.264/AAC) | Kiểm tra Magic Bytes `ftyp` tại offset 4..7 |
| `SOUND` | 20 MB | `audio/wav`, `audio/mpeg` (`.mp3`) | Voice ghi âm: 16kHz, 16-bit, Mono WAV, `500ms <= duration <= 300000ms` |

---

## 3. Giao thức UDP Mạng LAN (Không qua Server)
1. **LAN Discovery (UDP Broadcast — Port `7000`):**
   - Broadcast Request tới `255.255.255.255:7000`: `DISCOVER_CHAT|<username>|<localUdpPort>`
   - Unicast Response trả trực tiếp IP/Port nguồn: `CHAT_PEER|<username>|<localUdpPort>`
2. **LAN Direct P2P Chat (UDP Unicast — Port `6000..6999`):**
   - JSON UTF-8 trong `DatagramPacket`: `{ "type":"UDP_P2P", "sender":"an_ng", "content":"Xin chào", "seq":1, "sentTimeMs":1763992000000 }`
3. **LAN Group Multicast (UDP Multicast — `239.1.1.1:8000`, `TTL=1`):**
   - JSON UTF-8 trong `DatagramPacket`: `{ "type":"UDP_MULTICAST", "room":"LAN-Room-1", "sender":"an_ng", "content":"Hello nhóm!", "sentTimeMs":1763992000000 }`

---

## 4. Bảng mã lỗi toàn hệ thống (Global Error Code Registry)

| Mã lỗi | Ý nghĩa | Hành vi bắt buộc của Server / Client |
| :--- | :--- | :--- |
| `ERR_TLS_001` | Chứng chỉ Server không hợp lệ / sai CN-SAN / hết hạn | Client hủy kết nối ngay, không bypass TrustAll |
| `ERR_AUTH_001` | Chưa đăng nhập (`authenticated == false`) | Server từ chối packet; đóng kết nối nếu tái phạm > 3 lần |
| `ERR_AUTH_002` | Sai username hoặc password | Trả thông báo chung (không lộ username có tồn tại hay không) |
| `ERR_AUTH_003` | Tài khoản bị khóa tạm (sai > 5 lần / 5 phút) | Chặn login trong 5 phút |
| `ERR_AUTH_004` | OTP sai / hết hạn (> 5 phút) / sai > 3 lần | Yêu cầu gửi lại OTP mới |
| `ERR_AUTH_005` | Trùng `username` hoặc `email` khi đăng ký | Bắt SQLState `23000`, yêu cầu đổi thông tin |
| `ERR_MAIL_001` | Gửi email SMTP OTP thất bại sau max retry (4 lần) | Rollback bản ghi OTP và báo lỗi cấu hình mail |
| `ERR_CHAT_001` | Không phải thành viên hội thoại hoặc thiếu quyền Admin/Owner | Từ chối thao tác; Client ẩn phòng nếu đã bị xóa |
| `ERR_CHAT_002` | JSON lỗi cú pháp, vượt 64 KB, sai độ dài tên hoặc emoji ngoài whitelist | Bỏ qua gói tin, không làm crash thread đọc |
| `ERR_CHAT_003` | Người nhận, phòng chat hoặc tin nhắn không tồn tại | Trả lỗi về requestId tương ứng |
| `ERR_MEDIA_001` | Quá dung lượng, sai MIME/Magic Bytes hoặc Image Bomb | Xóa file `.part`, đóng luồng 5001 |
| `ERR_MEDIA_002` | Sai SHA-256 checksum sau khi upload/download | Xóa file hỏng, yêu cầu thử lại |
| `ERR_MEDIA_003` | `transferToken` hết hạn hoặc sai chữ ký HMAC | Client gọi `TOKEN_REFRESH_REQUEST` trên Port 5000 rồi thử lại |
| `ERR_MEDIA_004` | Không tìm thấy file trên storage hoặc máy không có Micro | Hiển thị thông báo thân thiện, giữ fallback |
| `ERR_SYS_500` | Lỗi hệ thống / MySQL deadlock không phục hồi được | Ghi stacktrace vào log server, trả thông báo an toàn cho Client |