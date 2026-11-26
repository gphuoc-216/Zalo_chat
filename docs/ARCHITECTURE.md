# System Architecture — ZaloChat Java

## 1. Kiến trúc tổng thể (High-Level Topology)
Hệ thống áp dụng kiến trúc **Dual-Channel TLS TCP Client–Server** kết hợp **Hybrid LAN UDP** và **External SMTP**:

```text
+-----------------------------------------------------------------------+
|                       JAVAFX DESKTOP CLIENT                           |
|  UI (JavaFX Thread) <-> Network Layer (Background Threads)            |
|  - TlsControlClient (Port 5000: Read Thread + Write/Send Thread)      |
|  - TlsBinaryClient  (Port 5001: 64KB Chunk Streaming + SHA-256)       |
|  - UdpLanDiscovery  (Port 7000: Broadcast DISCOVER_CHAT)              |
|  - UdpP2pChat       (Port 6000..6999: Direct Unicast P2P)             |
|  - UdpMulticastRoom (239.1.1.1:8000: Group Multicast, TTL=1)          |
|  - Local Disk Cache (~/.zalochat/cache/ thumbs, videos, audio)        |
+-------------------+-------------------------------+-------------------+
                    | TCP+TLS 1.2/1.3 (:5000)       | TCP+TLS 1.2/1.3 (:5001)
                    | NDJSON UTF-8 (<= 64KB/frame)  | Binary Framing (64KB chunks)
                    v                               v
+-----------------------------------------------------------------------+
|                           ZALOCHAT SERVER                             |
|  +-----------------------------+   +-------------------------------+  |
|  | ControlServer (:5000)       |   | BinaryMediaServer (:5001)     |  |
|  | - SSLServerSocket           |   | - SSLServerSocket             |  |
|  | - ClientSession + sendLock  |   | - mediaExecutor (Fixed 16)    |  |
|  | - HeartbeatScanner (10s)    |   | - Video Semaphore(8)          |  |
|  +--------------+--------------+   +---------------+---------------+  |
|                 |                                  |                  |
|  +--------------v----------------------------------v---------------+  |
|  |                        SERVICE LAYER                            |  |
|  | AuthService | MailOtpService | ChatService | GroupService       |  |
|  | MediaService | PresenceService                                  |  |
|  +--------------+----------------------------------+---------------+  |
|                 |                                  |                  |
|  +--------------v--------------+   +---------------v---------------+  |
|  | DAO LAYER (JDBC + HikariCP) |   | LOCAL FILE STORAGE            |  |
|  | UserDAO, OtpDAO, ConvDAO,   |   | /storage/tmp/{id}.part        |  |
|  | MessageDAO, AttachmentDAO,  |   | /storage/files/{yyyy}/{MM}/   |  |
|  | ReceiptDAO                  |   | /storage/thumbs/{id}.jpg      |  |
|  +--------------+--------------+   | /storage/videos/{yyyy}/{MM}/  |  |
+-----------------|------------------+-------------------------------+--+
                  | JDBC (utf8mb4)                  | SMTP STARTTLS :587
                  v                                 v
           +-------------+                  +---------------+
           |  MySQL 8.0  |                  |  SMTP Server  |
           +-------------+                  +---------------+
```

## 2. Cấu trúc Maven Multi-Module
```text
ZaloChat/
├── pom.xml (Parent POM - Java 17, Jackson, BCrypt, HikariCP, MySQL, JavaFX, JUnit 5)
├── docs/
├── CLAUDE.md
├── shared/
│   └── src/main/java/com/zalochat/shared/
│       ├── protocol/   (Packet.java, PacketType.java, ErrorCode.java, BinaryHeader.java)
│       ├── model/      (User.java, UserProfileDTO.java, Conversation.java,
│       │                Message.java, Attachment.java, Receipt.java)
│       └── util/       (JsonUtil.java, HashUtil.java, TimeUtil.java, MagicBytesUtil.java)
├── server/
│   └── src/main/java/com/zalochat/server/
│       ├── ServerMain.java
│       ├── config/     (ServerConfig.java, SslContextFactory.java, DbPool.java)
│       ├── network/    (ControlServer.java, ClientSession.java, BinaryMediaServer.java)
│       ├── service/    (AuthService.java, MailOtpService.java, ChatService.java,
│       │                GroupService.java, MediaService.java, PresenceService.java)
│       ├── dao/        (UserDAO.java, OtpDAO.java, ConversationDAO.java,
│       │                MessageDAO.java, AttachmentDAO.java, ReceiptDAO.java)
│       └── certs/      (server.p12 - KHÔNG commit lên Git, không copy sang Client)
└── client/
    └── src/main/java/com/zalochat/client/
        ├── ClientApp.java
        ├── network/    (TlsControlClient.java, TlsBinaryClient.java,
        │                UdpLanDiscovery.java, UdpP2pChat.java, UdpMulticastRoom.java)
        ├── media/      (AudioRecorder.java, AudioPlaybackManager.java,
        │                ImageThumbnailer.java, VideoPlayerHelper.java, LocalMediaCache.java)
        ├── ui/         (LoginController.java, RegisterOtpController.java,
        │                ChatMainController.java, EmojiPickerPane.java,
        │                GroupModalController.java, LanChatController.java)
        └── certs/      (server.crt - Public Certificate tin cậy Server)
```

## 3. Mô hình đa luồng & Đồng bộ (Concurrency Architecture)

### Phía Server
| Thành phần | Cơ chế Threading / Concurrency | Mục đích & Bảo vệ |
| :--- | :--- | :--- |
| `ControlServer` Accept Loop | Main Accept Thread + `Executors.newCachedThreadPool()` | Nhận `SSLSocket` liên tục không block; mỗi Client chạy 1 handler riêng |
| `activeSessions` | `ConcurrentHashMap<Long, ClientSession>` | Quản lý phiên online thread-safe; dùng `.compute()` khi đá phiên đăng nhập trùng |
| `ClientSession` Write | `ReentrantLock sendLock` + bounded `ArrayBlockingQueue(500)` | Tránh byte JSON bị trộn lẫn khi nhiều thread cùng broadcast; ngắt kết nối slow consumer nếu queue đầy |
| `ClientSession` Cleanup | `AtomicBoolean cleanedUp` | Đảm bảo xóa session, đóng socket, ghi DB OFFLINE và broadcast chỉ chạy **đúng 1 lần** (idempotent) |
| `broadcastExecutor` | `Executors.newFixedThreadPool(16)` | Fan-out tin nhắn nhóm bất đồng bộ trên snapshot danh sách thành viên |
| `BinaryMediaServer` | `mediaExecutor` (`newFixedThreadPool(16)`) + `Semaphore(8)` cho Video > 20 MB | Tách hoàn toàn I/O file khỏi kênh chat Port 5000 |
| Background Schedulers | `ScheduledExecutorService` | (1) Quét Heartbeat zombie mỗi 10s (timeout > 45s); (2) Dọn file `.part`/orphan mỗi 30 phút |
| In-Memory Caches | `ConcurrentHashMap<Long, Set<Long>> groupMembersCache`, `ConcurrentHashMap<Long, UserProfileDTO> userProfileCache`, `ConcurrentHashMap<String, LoginAttemptBucket> loginRateLimits` | Giảm tải truy vấn MySQL trên đường nóng (hot path) |

### Phía Client (JavaFX)
- **JavaFX Application Thread:** Chỉ render UI và nhận sự kiện click/phím; mọi cập nhật từ network thread bắt buộc qua `Platform.runLater()`.
- **Control Read Thread (1 thread duy nhất):** Đọc vòng lặp `BufferedReader.readLine()` từ Port 5000, dispatch JSON tới handler.
- **Control Write / Heartbeat Thread:** Gửi packet JSON qua `ReentrantLock` + `ScheduledExecutorService` gửi `PING` mỗi 15 giây (nếu quá 20s không thấy `PONG` → đóng socket và Auto-Reconnect Exponential Backoff `2s, 4s, 8s, max 30s`).
- **Media Transfer Pool:** `ExecutorService` tải lên/xuống trên Port 5001 kèm deduplication `ConcurrentHashMap<String, CompletableFuture<Image>>`.
- **Audio Singleton (`AudioPlaybackManager`):** Tối đa 1 luồng ghi âm `TargetDataLine` và 1 luồng phát âm thanh tại một thời điểm.

## 4. Kiến trúc bảo mật (Security Boundaries)
1. **Transport Security:** Chỉ bật `TLSv1.2`, `TLSv1.3`; tắt hoàn toàn SSLv3, TLS 1.0, TLS 1.1. Client kiểm tra chứng chỉ qua Custom TrustStore nạp `server.crt` (kiểm tra CN/SAN + Validity + TrustChain — **CẤM** dùng TrustAll).
2. **State Gate:** `ClientSession` phải đi qua luồng `TCP_CONNECTED → TLS_READY → AUTHENTICATED → CLOSED`. Chưa `AUTHENTICATED` chỉ được gọi `REGISTER_REQUEST`, `VERIFY_OTP_REQUEST`, `LOGIN_REQUEST`, `PING`.
3. **Zero-Trust Identity:** Server bỏ qua mọi `senderId` từ Client gửi lên, luôn gắn `session.getUserId()`.
4. **Binary Channel Auth:** Port 5001 xác thực bằng `transferToken` (HMAC-SHA256 ký bởi Server Secret, TTL 15 phút) + xác minh quyền thành viên `conversation_members` trước khi cho phép tải file (chống IDOR).
5. **Storage Isolation:** File lưu theo UUID trên disk (không dùng `originalName` làm path để chống Path Traversal `../`); xác thực Magic Bytes + kiểm tra Image Bomb (<= 10000x10000px).

## 5. Vòng đời khởi động Server (`ServerMain`)
1. Nạp cấu hình từ `ServerConfig` (biến môi trường + properties).
2. Khởi tạo `DbPool` (HikariCP kết nối MySQL `utf8mb4`).
3. Chạy reset trạng thái sau crash: `UPDATE users SET status = 'OFFLINE'`.
4. Khởi tạo `SSLContext` từ `server.p12`.
5. Khởi chạy `BinaryMediaServer` (Port 5001) và `ControlServer` (Port 5000).
6. Khởi chạy `HeartbeatScanner` (mỗi 10s) và `OrphanFileCleaner` (mỗi 30 phút).
7. Đăng ký `Runtime.getRuntime().addShutdownHook(...)` để đóng socket, executor và DbPool sạch sẽ.