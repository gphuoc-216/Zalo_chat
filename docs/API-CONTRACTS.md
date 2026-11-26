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
| `LOGIN_RESULT` | S → C | `{ "success": true, "userId": 101, "username": "an_ng", "displayName": "Nguyen An", "avatarUrl": null, "serverTimeMs": 1763991900123, "transferToken": "hmac-token", "email": "an@gmail.com" }` (`email` là Gmail của chính người đăng nhập, để Client hiển thị trong hộp thoại hồ sơ) |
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

#### E. Bạn bè & tìm kiếm qua Gmail (Phiên 1) — quan hệ `relation` luôn tính theo góc nhìn của người nhận gói: `NONE` | `PENDING_SENT` | `PENDING_RECEIVED` | `ACCEPTED`
| Type | Hướng | Payload chính |
| :--- | :---: | :--- |
| `USER_SEARCH_REQUEST` | C → S | `{ "keyword": "an@gmail.com" }` — Gmail khớp **chính xác** (không phân biệt hoa thường); `username`/`displayName` khớp một phần. Tối đa 100 ký tự, rỗng → danh sách rỗng, quá dài → `ERR_CHAT_002`. Chỉ trả user đã xác thực, loại trừ chính mình, tối đa 20 kết quả. |
| `USER_SEARCH_RESULT` | S → C | `{ "users": [ { "userId": 205, "username": "binh_tr", "displayName": "Tran Binh", "avatarUrl": null, "status": "ONLINE", "lastSeenAt": 1763991900000, "relation": "NONE" } ] }` (không có `email`; dùng chung cho `USER_SEARCH` cũ nhưng `USER_SEARCH` không có `relation`) |
| `FRIEND_REQUEST_SEND` | C → S | `{ "targetUserId": 205 }` — Server tạo `PENDING` (người kia online nhận `FRIEND_REQUEST_INCOMING`). Nếu đối phương đã mời mình trước → tự chuyển `ACCEPTED` và đẩy `FRIEND_STATUS_UPDATED` cho họ. Gửi lại khi đã `PENDING_SENT`/`ACCEPTED` là idempotent. Lỗi: tự mời mình/thiếu id `ERR_CHAT_002`; user không tồn tại hoặc chưa xác thực `ERR_CHAT_003`. |
| `FRIEND_REQUEST_INCOMING` | S → C (push) | `{ "userId": 101, "username": "an_ng", "displayName": "Nguyen An", "avatarUrl": null, "createdAt": 1763992000100 }` (`userId` = người gửi lời mời) |
| `FRIEND_REQUEST_RESPOND` | C → S | `{ "targetUserId": 101, "action": "ACCEPT|REJECT" }` — `ACCEPT` chỉ hợp lệ với lời mời **người kia gửi cho mình**; `REJECT` là người nhận từ chối hoặc người gửi hủy lời mời. Không có lời mời / tự chấp nhận lời mời của mình / `REJECT` khi đã là bạn → `ERR_CHAT_003`; `action` lạ → `ERR_CHAT_002`. |
| `FRIEND_REMOVE` | C → S | `{ "targetUserId": 205 }` — hủy kết bạn; chưa là bạn → `ERR_CHAT_003`. |
| `FRIEND_STATUS_UPDATED` | S → C | `{ "userId": 205, "username": "binh_tr", "displayName": "Tran Binh", "avatarUrl": null, "relation": "ACCEPTED" }` — là phản hồi (cùng `requestId`) cho 3 gói trên và cũng được đẩy real-time cho **phía còn lại** (nếu online); `userId` luôn là người **kia**. |
| `FRIEND_LIST_FETCH` | C → S | `{}` |
| `FRIEND_LIST_RESULT` | S → C | `{ "friends": [ { "userId": 205, "username": "binh_tr", "email": "binh@gmail.com", "displayName": "Tran Binh", "avatarUrl": null, "status": "ONLINE|OFFLINE", "lastSeenAt": 1763991900000 } ], "pending": [ { "userId": 101, "username": "an_ng", "displayName": "Nguyen An", "avatarUrl": null, "direction": "INCOMING|OUTGOING", "createdAt": 1763992000100 } ] }` (`email` chỉ lộ cho bạn đã `ACCEPTED`) |
| *(ghi chú)* | | `PRESENCE_UPDATE` (mục D) giờ cũng được gửi cho bạn bè dù chưa chung hội thoại. Mọi gói trên yêu cầu đã đăng nhập (`ERR_AUTH_001`). Không thêm mã lỗi mới. |

#### F. Gọi thoại 1-1 qua UDP & Chia sẻ màn hình (Phiên 2) — chỉ báo hiệu đi Port 5000; âm thanh đi UDP trực tiếp giữa 2 client, khung hình đi Port 5001
| Type | Hướng | Payload chính |
| :--- | :---: | :--- |
| `CALL_INVITE` | C → S | `{ "callId": "uuid-v4", "conversationId": 12, "calleeId": 205, "callerUdpPort": 53012 }` (`conversationId` tùy chọn, có thì cả hai phải là thành viên → `ERR_CHAT_001`). `callId` không phải UUID / cổng ngoài 1..65535 / tự gọi mình → `ERR_CHAT_002`; người nhận không tồn tại → `ERR_CHAT_003`. Phản hồi (cùng `requestId`): `CALL_INVITE { "callId", "state": "RINGING" }` **hoặc** `CALL_BUSY`. |
| `CALL_BUSY` | S → C | `{ "callId": "uuid", "reason": "BUSY|OFFLINE" }` — trả thay cho phản hồi INVITE khi người nhận offline, người nhận hoặc chính người gọi đang trong cuộc gọi khác. |
| `CALL_INCOMING` | S → C (push) | `{ "callId", "conversationId", "caller": { "userId", "username", "displayName", "avatarUrl" }, "callerIp": "192.168.1.10", "callerUdpPort": 53012 }` (IP do Server lấy từ kết nối TLS của người gọi) |
| `CALL_ACCEPT` | C → S | `{ "callId", "calleeUdpPort": 53020 }` → phản hồi `CALL_ACCEPT { "callId", "state": "ACTIVE" }`; Server đẩy cho người gọi `CALL_ACCEPT { "callId", "calleeId", "calleeIp", "calleeUdpPort" }`. Cuộc gọi không còn / không phải người nhận → `ERR_CHAT_003`. |
| `CALL_REJECT` | C → S | `{ "callId" }` (người nhận từ chối khi đang đổ chuông; không phản hồi). Server đẩy `CALL_REJECT { "callId", "reason": "REJECTED" }` cho người gọi. |
| `CALL_END` | C ↔ S | C → S: `{ "callId" }` (người gọi hủy khi đang đổ chuông, hoặc một bên cúp máy; không phản hồi). S → C (push cho bên còn lại): `{ "callId", "reason": "HANGUP|NO_ANSWER|DISCONNECTED" }`. `NO_ANSWER` sau 45 s đổ chuông; `DISCONNECTED` khi một bên mất kết nối/đăng xuất/bị đá. |
| `SCREEN_SHARE_START` | C → S | `{ "conversationId": 12 }` — thành viên hội thoại P2P hoặc Group. Mỗi hội thoại tối đa 1 người trình chiếu, mỗi người chỉ phát ở 1 hội thoại: vi phạm → `ERR_CHAT_002`; không phải thành viên → `ERR_CHAT_001`. Phản hồi `SCREEN_SHARE_STATE`. |
| `SCREEN_SHARE_STOP` | C → S | `{ "conversationId": 12 }` — chỉ người đang phát (khác → `ERR_CHAT_001`); chưa ai phát thì idempotent. Phản hồi `SCREEN_SHARE_STATE` với `sharing:false`. |
| `SCREEN_SHARE_STATE` | S → C | `{ "conversationId": 12, "sharing": true, "sharerId": 101, "sharerName": "Nguyen An" }` — phản hồi START/STOP và push cho các thành viên online khi phiên bắt đầu/kết thúc (kể cả khi người phát mất kết nối). `sharing:false` kèm `sharerId`/`sharerName` của người vừa dừng. |

**UDP thoại (không qua Server):** mỗi client mở `DatagramSocket(0)` (cổng ngẫu nhiên, chạy được nhiều client trên cùng máy) và gửi cổng đó qua `CALL_INVITE` / `CALL_ACCEPT`. Gói UDP = 12 byte header `[magic int32 0x5A564F43 "ZVOC" | seq int32 | timestamp ms int32]` (big-endian) + 640 byte PCM (20 ms, 16 kHz, 16-bit, mono, little-endian: `AudioFormat(16000, 16, 1, true, false)`) = 652 byte. Bên nhận bỏ gói sai magic/độ dài và gói có `seq` không lớn hơn `seq` đã nhận (trễ/đảo/trùng); jitter buffer đợi 3 khung rồi mới phát.

**Port 5001 — chia sẻ màn hình** (header `ZLCH` như §2.1, JSON header `{ "transferToken": "...", "conversationId": 12 }`; server trả 1 dòng JSON `{"status":"OK"}` hoặc `{"status":"ERROR","code":"ERR_*","message":"..."}`):
- `0x04 SCREEN_FRAME_PUSH` — chỉ người đang phát (đã `SCREEN_SHARE_START`) → không phải người phát `ERR_CHAT_001`, đã có kênh đẩy `ERR_CHAT_002`. Sau `OK`, client gửi liên tục `[int32 độ dài | JPEG]`; độ dài `0` = dừng. JPEG ≤ 1 500 000 byte và phải bắt đầu bằng `FF D8 FF`, vi phạm hoặc đứt kết nối = Server dừng phiên và phát `SCREEN_SHARE_STATE sharing:false`.
- `0x05 SCREEN_FRAME_SUBSCRIBE` — thành viên hội thoại (người ngoài → `ERR_CHAT_001`; không ai đang phát → `ERR_CHAT_003`). Sau `OK` Server ghi `[int32 độ dài | JPEG]` cho tới khi phiên kết thúc rồi ghi độ dài `0` và đóng. Relay theo **latest-frame-wins**: hàng đợi 2 khung/người xem, đầy thì bỏ khung cũ nhất nên người xem chậm không làm trễ người phát hay người xem khác.
- Client phát: `java.awt.Robot` 6 FPS, thu nhỏ giữ tỷ lệ rộng tối đa 1280 px, JPEG quality 0.60. Token sai/hết hạn → `ERR_MEDIA_003`.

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
  - `0x04` (`SCREEN_FRAME_PUSH`) / `0x05` (`SCREEN_FRAME_SUBSCRIBE`): kết nối sống lâu để đẩy / nhận khung hình chia sẻ màn hình — xem §1.2.F.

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