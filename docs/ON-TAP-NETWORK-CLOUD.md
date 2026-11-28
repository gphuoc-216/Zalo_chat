# ÔN TẬP BẢO VỆ ĐỒ ÁN — GÓC NHÌN NETWORK & CLOUD (ZaloChat Java)

> Tài liệu đọc-hiểu code thực tế cho 4 mảng: **SSL/TLS**, **State (Heartbeat / Presence / Reconnect / Typing / Receipts)**, **Gọi thoại UDP**, **Chia sẻ màn hình**.
> Mọi tên file, class, hàm và **số dòng (L…)** đều lấy từ code hiện tại trong repo (ngày 2026-11-28). Nếu sau này sửa code, số dòng có thể lệch vài dòng — tìm theo tên hàm.
>
> Quy ước đường dẫn rút gọn: `server/…` = `server/src/main/java/com/zalochat/server/…`, `client/…` = `client/src/main/java/com/zalochat/client/…`, `shared/…` = `shared/src/main/java/com/zalochat/shared/…`.

---

## Mục lục
- [PHẦN 0 — Bản đồ kiến trúc tổng quan](#phần-0--bản-đồ-kiến-trúc-tổng-quan)
- [PHẦN 1 — SSL/TLS & bảo mật kênh truyền](#phần-1--ssltls--bảo-mật-kênh-truyền)
- [PHẦN 2 — State: Heartbeat, Presence, Auto-Reconnect, Typing, Receipts](#phần-2--state-heartbeat-presence-auto-reconnect-typing-receipts)
- [PHẦN 3 — Gọi thoại 1-1 qua UDP](#phần-3--gọi-thoại-1-1-qua-udp)
- [PHẦN 4 — Chia sẻ màn hình (Relay + PiP)](#phần-4--chia-sẻ-màn-hình-relay--pip)
- [PHẦN 5 — Checklist demo 5 phút](#phần-5--checklist-demo-5-phút)

---

## PHẦN 0 — Bản đồ kiến trúc tổng quan

```text
        Máy Client A (JavaFX)                                   Máy Client B (JavaFX)
 +-----------------------------------+                   +-----------------------------------+
 | ChatMainController (FX Thread)    |                   | ChatMainController (FX Thread)    |
 |  TlsControlClient  ---------------+---+           +---+--------------- TlsControlClient   |
 |  TlsBinaryClient   -------------+ |   |           |   | +------------- TlsBinaryClient     |
 |  VoiceCallManager (UDP socket)  | |   |           |   | |  VoiceCallManager (UDP socket)   |
 +-------------------|-------------|-+   |           |   +-|-------------|-------------------+
                     |             |     |           |     |             |
                     |   TCP+TLS :5001   | TCP+TLS :5000   |  TCP+TLS :5001
                     |   (Binary/Relay)  | (NDJSON Control)|  (Binary/Relay)
                     |             v     v           v     v             |
                     |     +--------------------------------------+     |
                     |     |               SERVER                 |     |
                     |     |  ControlServer (:5000)               |     |
                     |     |   ClientSession / AuthService        |     |
                     |     |   PresenceService / ChatService      |     |
                     |     |   CallSignalingService (báo hiệu)    |     |
                     |     |   ScreenShareService (phiên chia sẻ) |     |
                     |     |  BinaryMediaServer (:5001)           |     |
                     |     |   upload/download + relay khung hình |     |
                     |     +------------------+-------------------+     |
                     |                        | JDBC + HikariCP          |
                     |                        v                          |
                     |              +-------------------+                |
                     |              |  MySQL 8.0 :3306  |                |
                     |              |  users, messages, |                |
                     |              |  message_receipts |                |
                     |              +-------------------+                |
                     |                                                   |
                     +====== UDP P2P (âm thanh, cổng ngẫu nhiên) ========+
                        Không đi qua Server — Server chỉ trao đổi IP:port
```

### Vì sao tách 2 cổng TCP `5000` và `5001`?

| | Port 5000 — `ControlServer` | Port 5001 — `BinaryMediaServer` |
|---|---|---|
| Nội dung | Gói JSON nhỏ (NDJSON, mỗi dòng ≤ 64 KB — `Packet.MAX_FRAME_BYTES` tại `shared/protocol/Packet.java` L13) | Byte nhị phân lớn: file/ảnh/video (chunk 64 KB — `BinaryHeader.CHUNK_SIZE` L21), khung JPEG màn hình |
| Đặc tính | Nhiều gói, cần **độ trễ thấp**, sống suốt phiên đăng nhập | Ít kết nối nhưng **băng thông lớn**, có thể kéo dài nhiều phút |
| Xác thực | `LOGIN_REQUEST` (BCrypt) | `transferToken` HMAC (do Port 5000 cấp) |

Nếu gộp chung một cổng: upload video 100 MB sẽ **chặn đầu hàng (Head-of-Line blocking)** — tin chat, PING, typing phải xếp hàng sau từng chunk video, gây trễ và heartbeat timeout. Tách cổng = tách **control plane** và **data plane** (giống kiến trúc SDN / CDN tách API và media).

### Khi nào TCP, khi nào UDP?
- **TCP (+TLS):** mọi thứ **không được mất / sai thứ tự**: tin nhắn, báo hiệu cuộc gọi, file, khung màn hình (JPEG hỏng 1 byte là hỏng ảnh).
- **UDP:** **âm thanh thời gian thực** (`VoiceCallManager`). Mất 1 gói 20 ms chỉ "nấc" một chút; còn TCP sẽ **truyền lại** gói mất → toàn bộ âm thanh phía sau bị dồn trễ (độ trễ quan trọng hơn độ toàn vẹn). Ngoài ra UDP còn dùng cho mục LAN (Broadcast :7000, Multicast 239.1.1.1:8000) — ngoài phạm vi tài liệu này.

---

## PHẦN 1 — SSL/TLS & bảo mật kênh truyền

### 1.1 Kiến trúc & sơ đồ luồng

```text
 Admin (1 lần)                       Server                                   Client A
 scripts/gen-certs.bat 26.50.180.65
   keytool -genkeypair  ---> server/certs/server.p12 (private key + cert)
   keytool -exportcert  ---------------------------------------------> client/certs/server.crt (chỉ public cert)

 Khởi động:
   SslContextFactory.create(p12, pass)  -> KeyStore PKCS12 -> KeyManagerFactory -> SSLContext
   SslContextFactory.newServerSocket()  -> SSLServerSocket, chỉ bật TLSv1.3/TLSv1.2

 Kết nối:                                                     ClientApp.connect() -> TlsControlClient.connect(host,5000,crt)
                                                                trustOnly(server.crt) -> TrustStore chỉ chứa 1 cert
                                                                setEndpointIdentificationAlgorithm("HTTPS")
            <------------- TCP SYN / SYN-ACK / ACK (timeout 10 s) ---------------
            <------------- ClientHello (TLS1.3/1.2) ------------------------------
 ClientSession.startTls()
  setEnabledProtocols(PROTOCOLS)
  startHandshake() (timeout 10 s)  ------ ServerHello + Certificate (SAN) ------->
                                                                Kiểm tra: (1) chữ ký có khớp server.crt tin cậy?
                                                                          (2) host "26.50.180.65" có trong SAN?
                                                                          (3) còn hạn?
            <------------- Finished (khóa phiên đã thỏa thuận) -------------------
 state = TLS_READY, setSoTimeout(60 s) — chưa login quá 60 s là cắt
            <------------- LOGIN_REQUEST (đã mã hóa) ------------------------------
 AuthService.login -> BCrypt verify -> markAuthenticated() -> state = AUTHENTICATED
            -------------- LOGIN_RESULT { transferToken = userId.exp.HMAC } ------->
 Port 5001: client gửi transferToken trong BinaryHeader -> AuthService.verifyToken()
```

**Trường hợp biên / lỗi:**
| Tình huống | Chuyện gì xảy ra | Code |
|---|---|---|
| Client kết nối bằng IP **không có trong SAN** (vd đổi IP Radmin) | Handshake ném `SSLHandshakeException` (No subject alternative names matching…), client không kết nối được | `TlsControlClient.connect` L88, `TlsBinaryClient.connect` L343 |
| Kẻ giả mạo đứng giữa (MITM) trình cert khác | Cert không do `server.crt` ký → `trustOnly` từ chối | `TlsControlClient.trustOnly` L105–119 |
| Client cũ chỉ hỗ trợ TLS 1.0/1.1 | Không có giao thức chung → handshake thất bại, server log `TLS handshake rejected` | `ClientSession.startTls` L56, `ControlServer.handle` L155–156 |
| Mở TCP rồi im lặng (Slowloris) | Handshake timeout 10 s; sau TLS mà chưa login thì idle 60 s | `ClientSession` L27–28, L57–59 |
| Gửi gói nghiệp vụ khi chưa login | Trả `ERR_AUTH_001`; quá 3 lần → `closeAfterFlush()` | `ControlServer.dispatch` L200–209 |
| Token Port 5001 giả / hết hạn | `verifyToken` trả `-1` → `ERR_MEDIA_003` | `AuthService.verifyToken` L275–286 |

### 1.2 Thư viện & API

| Thư viện / Class | Dùng để làm gì trong dự án | Vì sao chọn |
|---|---|---|
| `javax.net.ssl.SSLContext`, `SSLServerSocket`, `SSLSocket` (JSSE) | Tạo kênh TLS cho cả :5000 và :5001 | Có sẵn trong JDK, không thêm dependency; đề bài yêu cầu socket thuần (không Netty/Spring) |
| `java.security.KeyStore` (`PKCS12` và `getDefaultType()`) | Server: nạp `server.p12` (key + cert). Client: tạo TrustStore trống rồi thêm đúng 1 cert | PKCS12 là chuẩn mở, `keytool` sinh trực tiếp; không phụ thuộc định dạng JKS cũ |
| `javax.net.ssl.KeyManagerFactory` | Đưa private key vào `SSLContext` để server "chứng minh danh tính" | Cách chuẩn của JSSE |
| `javax.net.ssl.TrustManagerFactory` | Client chỉ tin `server.crt` | Thay cho "TrustAll" (cấm) — vẫn kiểm tra chữ ký + hạn + hostname |
| `java.security.cert.CertificateFactory("X.509")` | Đọc file `server.crt` (PEM) thành `Certificate` | Chuẩn X.509 |
| `SSLParameters.setEndpointIdentificationAlgorithm("HTTPS")` | Bật **kiểm tra hostname/SAN** như trình duyệt | Mặc định `SSLSocket` thô **không** kiểm tra hostname → dễ bị MITM nếu kẻ xấu có cert hợp lệ khác |
| `keytool` (JDK) | Sinh cặp khóa RSA 2048, SHA256withRSA, SAN | Có sẵn cùng JDK, không cần OpenSSL |
| BCrypt (`HashUtil.bcryptVerify`) | Băm mật khẩu cost 12 | Chậm có chủ đích, chống brute-force offline |
| `HashUtil.hmacSha256Hex` + `MessageDigest.isEqual` | Ký / kiểm `transferToken` | HMAC không giả được nếu không có secret; `isEqual` so sánh thời gian hằng → chống timing attack |

### 1.3 Code walkthrough (đọc theo thứ tự)

**① `scripts/gen-certs.bat`**
- L7–11: tạo chuỗi SAN `DNS:localhost,IP:127.0.0.1` + IP truyền vào (vd `26.50.180.65`). IP được kiểm tra bằng regex trước.
- L17–19: `keytool -genkeypair … -keyalg RSA -keysize 2048 -sigalg SHA256withRSA -validity 365 -ext "SAN=%SAN%" -storetype PKCS12` → `server/certs/server.p12`.
- L21–22: `keytool -exportcert -rfc` → chỉ xuất **public cert** ra `client/certs/server.crt`. **Private key không bao giờ rời Server.**

**② `server/config/SslContextFactory.java`**
```java
17  public static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};
...
26    KeyStore ks = KeyStore.getInstance("PKCS12");
27    try (InputStream in = Files.newInputStream(p12)) { ks.load(in, password); }
30    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
31    kmf.init(ks, password);
32    Arrays.fill(password, '\0');        // xóa mật khẩu khỏi RAM ngay sau khi dùng
33    SSLContext ctx = SSLContext.getInstance("TLS");
34    ctx.init(kmf.getKeyManagers(), null, null);
...
40    SSLServerSocket s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(port);
41    s.setEnabledProtocols(PROTOCOLS);   // tắt SSLv3, TLS1.0, TLS1.1
```
- Dùng chung cho cả `ControlServer` (:5000) và `BinaryMediaServer` (:5001) → cùng một chính sách TLS.
- `try-with-resources` L27 đóng file `.p12` kể cả khi lỗi.

**③ `server/network/ClientSession.java` — `startTls()` L55–61**
```java
56    socket.setEnabledProtocols(SslContextFactory.PROTOCOLS);
57    socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);   // 10 s
58    socket.startHandshake();
59    socket.setSoTimeout(PRE_AUTH_IDLE_TIMEOUT_MS); // 60 s khi chưa login
60    state = State.TLS_READY;
```
- Máy trạng thái `TCP_CONNECTED → TLS_READY → AUTHENTICATED → CLOSED` (enum L24). Handshake chạy trên **luồng riêng của client** (`clientPool`, `ControlServer` L63–69), nên một client handshake chậm không chặn `acceptLoop`.

**④ `server/network/ControlServer.java`**
- `handle()` L138–170: `startTls()` → `readLoop()`; bắt riêng `SSLException` (L155) để log "TLS handshake rejected" thay vì crash; `finally` luôn gọi `session.closeOnce(...)` (dọn tài nguyên đúng 1 lần).
- **State Gate** L46–47 + L202–209: chỉ `REGISTER_REQUEST`, `VERIFY_OTP_REQUEST`, `LOGIN_REQUEST`, `PING` được phép trước khi đăng nhập.

**⑤ `client/network/TlsControlClient.java`**
- `trustOnly(Path crt)` L105–119: TrustStore rỗng (`ts.load(null, null)`) + **đúng 1** cert `zalochat-server` → client chỉ tin server của nhóm, không tin cả kho CA của hệ điều hành.
- `connect()` L81–103:
```java
84      plain.connect(new InetSocketAddress(host, port), 10_000);   // TCP connect timeout
85      SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true);
87      SSLParameters p = s.getSSLParameters();
88      p.setEndpointIdentificationAlgorithm("HTTPS"); // CN/SAN phải khớp host
89      p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
91      s.setSoTimeout(10_000);  s.startHandshake();  s.setSoTimeout(0);
```
  Nếu lỗi, khối `catch` L96–102 đóng `plain` socket → không rò file descriptor.
- `client/network/TlsBinaryClient.java` `connect()` L336–343 dùng lại `TlsControlClient.trustOnly` và cũng bật `"HTTPS"` → Port 5001 an toàn y như 5000.

**⑥ `server/service/AuthService.java` — token cho Port 5001**
- `issueToken()` L269–272: `userId.expiresAtMs.HMAC-SHA256(userId.expiresAtMs)`.
- `verifyToken()` L275–286: tách 3 phần, tính lại HMAC, so bằng `MessageDigest.isEqual` (L280, thời gian hằng), rồi kiểm hạn L282.

### 1.4 Liên hệ thực tế Network & Cloud
- **PKI & Certificate Pinning:** client chỉ tin đúng `server.crt` = "pin" chứng chỉ (app ngân hàng / mobile hay làm). Khác web: trình duyệt tin ~150 Root CA.
- **SAN & Hostname Verification:** giống cert HTTPS trên Load Balancer (AWS ACM, Let's Encrypt) — đổi domain/IP mà không cấp lại cert là lỗi ngay. Bài học thực tế trong dự án: đổi IP Radmin phải chạy lại `gen-certs.bat`.
- **MITM:** không có `setEndpointIdentificationAlgorithm` thì kẻ có **bất kỳ** cert hợp lệ nào cũng giả được server.
- **TLS termination:** Cloud thường kết thúc TLS ở Load Balancer; ở đây server Java tự kết thúc TLS (end-to-end tới process).
- **Signed token tách kênh:** `transferToken` giống **pre-signed URL của S3 / signed cookie CDN** — data plane xác thực mà không cần hỏi lại DB.
- **Chống Slowloris / tài nguyên treo:** timeout handshake 10 s, idle 60 s giống `client_header_timeout` của Nginx / idle timeout của ALB.

### 1.5 Câu hỏi "hỏi xoáy"
1. **Hỏi:** Tại sao không dùng TrustAll cho nhanh? — **Đáp:** TrustAll chấp nhận mọi cert → MITM đọc được mật khẩu và tin nhắn. Dự án dùng `TlsControlClient.trustOnly()` (L105) chỉ tin `server.crt`, cộng thêm kiểm SAN (L88).
2. **Hỏi:** Client giữ file gì, server giữ file gì? Lộ `server.crt` có sao không? — **Đáp:** Server giữ `server.p12` (private key). Client chỉ giữ `server.crt` (public). Lộ public cert không sao vì không có private key thì không ký được handshake (`gen-certs.bat` L21–22 chỉ export cert).
3. **Hỏi:** Vì sao phải có SAN chứa IP `26.50.180.65`? — **Đáp:** `setEndpointIdentificationAlgorithm("HTTPS")` so host client gõ với SAN; thiếu IP sẽ lỗi `No subject alternative names matching IP`. SAN được thêm ở `gen-certs.bat` L7–11.
4. **Hỏi:** TLS 1.2 và 1.3 khác gì, sao tắt 1.0/1.1? — **Đáp:** 1.3 bắt tay 1-RTT, bỏ cipher yếu (RSA key exchange, CBC); 1.0/1.1 có lỗ hổng (BEAST, POODLE-type) và đã bị IETF deprecate (RFC 8996). Khóa ở `SslContextFactory.PROTOCOLS` L17 và `ClientSession.startTls` L56.
5. **Hỏi:** Port 5001 không đăng nhập lại thì sao biết ai đang gửi? — **Đáp:** Dùng `transferToken` HMAC (`AuthService.issueToken` L269), server kiểm bằng `verifyToken` L275 rồi còn kiểm quyền thành viên hội thoại → chống IDOR.
6. **Hỏi:** Nếu kẻ tấn công mở 10 000 kết nối TCP không làm gì? — **Đáp:** Handshake timeout 10 s, chưa login quá 60 s bị cắt (`ClientSession` L27–28, L57–59); gửi gói khi chưa login quá 3 lần thì đóng (`ControlServer` L204–206).
7. **Hỏi:** Vì sao so sánh HMAC bằng `MessageDigest.isEqual` mà không dùng `equals`? — **Đáp:** `equals` dừng ở byte sai đầu tiên → đo thời gian đoán dần được chữ ký (timing attack). `isEqual` chạy thời gian hằng (`AuthService` L280).

---

## PHẦN 2 — State: Heartbeat, Presence, Auto-Reconnect, Typing, Receipts

### 2.1 Kiến trúc & sơ đồ luồng

**(a) Heartbeat + Presence + Auto-Reconnect**
```text
Client A                                   Server                                     Client B (bạn / chung hội thoại)
LOGIN_REQUEST ------------------------->  AuthService.login
                                           activeSessions.compute(...) (đá phiên cũ: kick FORCE_LOGOUT)
                                           userDao.setOnline()  --> MySQL users.status
                                           markAuthenticated() (soTimeout=0)
                                           presence.announce(ONLINE) ---------------> PRESENCE_UPDATE {ONLINE}
                                                                                      -> chấm xanh, header "Đang hoạt động"
mỗi 15 s: PING  ----------------------->  dispatch: PING -> touchHeartbeat()
          <------------------------------ PONG {serverTimeMs}  (bù lệch đồng hồ F11)
không có PONG sau 20 s -> close()          heartbeat-scanner (mỗi 10 s):
                                           now - lastHeartbeatMs > 45 s -> s.close()
   ...rớt mạng...                          readLoop kết thúc -> closeOnce():
                                             calls / screens / groupCalls.onDisconnect()
                                             AuthService.onSessionClosed():
                                               activeSessions.remove(uid, s) -> setOffline()
                                               presence.announce(OFFLINE) -----------> PRESENCE_UPDATE {OFFLINE, lastSeenAt}
onDisconnected() -> thanh đỏ "Mất kết nối"
reconnectLoop: chờ 2s,4s,8s,16s,30s,30s...
  connect() + LOGIN_REQUEST (mật khẩu giữ trong RAM)
  thành công -> startHeartbeat(), onReconnected(): tải lại hội thoại + tin bị lỡ
```

**(b) Typing + Receipts SENT → DELIVERED → READ**
```text
Client A gõ phím                 Server (ChatService)                                  Client B
onTyping(): tối đa 1 TYPING_START / 3 s
TYPING_START ------------------> typing(): kiểm thành viên, KHÔNG ghi DB
                                  pushTo(members) ---------------------------------> TYPING_INDICATOR{isTyping:true}
3 s không gõ -> TYPING_STOP ---->  ...                ----------------------------> {isTyping:false}
                                                         (B tự ẩn sau 5 s nếu mất gói STOP)

A gửi tin  ------------------->  sendP2p / groups.send: INSERT messages
                                  receiptDao.insertSent(state='SENT') cho từng người nhận
          <-------------------- MSG_ACK (A thấy "Đã gửi")   ------------------------> P2P_MSG_RECEIVE
                                                                                     B gửi ngay MSG_DELIVERED_ACK
                                  deliveredAck(): UPDATE ... SET state='DELIVERED'
                                       WHERE ... AND state='SENT'   (chỉ tiến)
          <-------------------- MSG_STATE_UPDATED{DELIVERED} (A thấy "Đã nhận")
                                                                                     B mở hội thoại + cửa sổ focus
                                  readReceipt(): advanceReadCursor + markRead     <-- MSG_READ_RECEIPT{lastReadMessageId}
                                       state IN ('SENT','DELIVERED') -> 'READ'
          <-------------------- MSG_STATE_UPDATED{READ} (A thấy "Đã xem")
B offline lúc A gửi: tin ở SENT; khi B login -> deliverOnLogin() đổi hàng loạt -> báo A "Đã nhận"
```

**Trường hợp biên / lỗi:**
| Tình huống | Xử lý | Code |
|---|---|---|
| Rút dây mạng (TCP không gửi FIN) | Server không biết ngay → scanner cắt sau > 45 s im lặng; client tự đóng sau 20 s không có PONG | `PresenceService.scan` L53–65, `TlsControlClient.startHeartbeat` L122–141 |
| Đăng nhập trên máy thứ 2 | Phiên cũ nhận `FORCE_LOGOUT` và bị đóng; phiên cũ đóng **không** ghi OFFLINE vì `activeSessions.remove(uid, s)` chỉ xóa nếu đúng phiên đó | `AuthService.login` L240–246, `onSessionClosed` L289–301 |
| Server từ chối khi reconnect (đổi mật khẩu, bị khóa) | Dừng thử, về màn đăng nhập | `ClientApp.reconnectLoop` L307–311 |
| Client đọc quá chậm (hàng đợi gửi đầy 500 gói) | Ngắt riêng client đó, không kéo chậm broadcast | `ClientSession.send` L71–80 |
| Gói `DELIVERED` đến sau `READ` | `UPDATE … WHERE state='SENT'` → không lùi trạng thái; client cũng chỉ tiến (`rank(state) > rank(m.state)`) | `ReceiptDAO.markDelivered` L68–77, `ChatMainController.applyState` L1892 |
| Mất gói `TYPING_STOP` | Client nhận tự ẩn sau 5 s | `ChatMainController.onTypingIndicator` L1932 |

### 2.2 Thư viện & API

| Thư viện / Class | Dùng để làm gì | Vì sao chọn |
|---|---|---|
| `java.util.concurrent.ScheduledExecutorService` | Client: PING mỗi 15 s. Server: quét zombie mỗi 10 s; hẹn giờ đổ chuông | Hẹn giờ trên luồng daemon riêng; `scheduleWithFixedDelay` không chồng lần chạy |
| `CompletableFuture.orTimeout()` | Mỗi request (kể cả PING) có hạn 20 s | Ghép request/response bất đồng bộ theo `requestId`, timeout gọn trong 1 dòng |
| `ConcurrentHashMap` | `activeSessions` (userId → phiên), `pending` (requestId → future) | Nhiều luồng client đọc/ghi đồng thời; `compute()` nguyên tử để đá phiên cũ |
| `ArrayBlockingQueue` (500) | Hàng đợi gửi của mỗi `ClientSession` | **Có giới hạn** → backpressure, không OOM khi client chậm |
| `ReentrantLock sendLock` | Ghi socket tuần tự | Hai luồng ghi xen kẽ sẽ trộn byte của 2 dòng JSON |
| `AtomicBoolean` (`cleanedUp`, `closed`, `reconnecting`) | Bảo đảm dọn dẹp / reconnect chạy **đúng 1 lần** | `compareAndSet` không cần khóa |
| JDBC `PreparedStatement` + HikariCP | Ghi `users.status`, `message_receipts` | Chống SQL injection; pool kết nối tái sử dụng |
| Jackson (`Packet.parse` / `toJson`) | Mã hóa/giải mã NDJSON | Chuẩn de-facto JSON cho Java |
| JavaFX `Platform.runLater`, `PauseTransition` | Cập nhật UI từ luồng mạng; hẹn giờ ẩn "đang soạn tin" | JavaFX chỉ cho sửa UI trên FX Thread; `PauseTransition` chạy luôn trên FX Thread nên không cần đồng bộ |

### 2.3 Code walkthrough

**① `shared/protocol/NdjsonReader.java`** — `readLine()` L26: đọc từng byte tới `\n`, quá `Packet.MAX_FRAME_BYTES` (64 KB) thì đánh dấu `tooBig` (L36) và ném `FrameTooLargeException` → chống gửi 1 dòng vô hạn làm OOM (lý do không dùng `BufferedReader.readLine()`).

**② `server/network/ClientSession.java`**
- Hàng đợi + luồng ghi riêng — `send()` L71–80, `writeLoop()` L96–108, `writeNow()` L111–125:
```java
74    if (!sendQueue.offer(p)) {            // không chặn người gọi
75      log.warn("Slow consumer ...");
76      close();  return false;
...
99        Packet p = sendQueue.take();        // luồng "session-writer" chờ gói
100       if (p == CLOSE_MARKER) break;       // "ghi hết rồi đóng"
...
113    sendLock.lock();
115      out.write(data);  out.flush();
123    } finally { sendLock.unlock(); }
```
- `markAuthenticated()` L140–144: `setSoTimeout(0)` — sau khi login, **không** dùng soTimeout để phát hiện chết nữa mà giao cho `PresenceService` (dựa trên `lastHeartbeatMs`, L41).
- `closeOnce()` L160–168: `cleanedUp.compareAndSet(false, true)` → hàm dọn chỉ chạy 1 lần dù bị gọi từ nhiều luồng (scanner, writer, reader).

**③ `server/network/ControlServer.java`**
- `PING` L213–216: `s.touchHeartbeat()` rồi trả `PONG { serverTimeMs }`.
- Constructor L74: mặc định quét `10_000` ms, timeout `45_000` ms.
- `handle()` finally L162–168: khi phiên đóng → `calls.onDisconnect`, `screens.onDisconnect`, `groupCalls.onDisconnect`, rồi `auth.onSessionClosed`.

**④ `server/service/PresenceService.java`**
- `scan()` L53–65: duyệt `sessions.values()`, `now - getLastHeartbeatMs() > timeoutMs` → `s.close()`. Bọc `try/catch RuntimeException` (L62) để một lỗi không làm **chết lịch quét** (ScheduledExecutor sẽ hủy task nếu task ném exception).
- `announce()` L68–86: lấy người chung hội thoại (`coMemberIds`) + bạn bè (`friendIds`, L73) từ DB, chỉ gửi cho ai **đang online** (L83–84).

**⑤ `server/service/AuthService.java`**
- `login()` L238–256:
```java
240    activeSessions.compute(u.userId(), (id, old) -> {
243        if (old != null && old != session) kicked[0] = old;
244        return session; });
246    if (kicked[0] != null) kicked[0].kick("Tài khoản đã đăng nhập trên thiết bị khác");
248      userDao.setOnline(u.userId());
249      session.markAuthenticated();
256    presence.announce(u.userId(), "ONLINE", now);
```
- `onSessionClosed()` L289–301: `activeSessions.remove(uid, s)` (remove **có điều kiện**) → chỉ phiên hiện hành mới được ghi OFFLINE.

**⑥ `server/service/ChatService.java` + `server/dao/ReceiptDAO.java`**
- `typing()` L341–349: kiểm thành viên rồi `pushTo` — **không đụng MySQL** (dữ liệu tạm, không đáng lưu).
- `deliveredAck()` L352–368: trong transaction kiểm tin thuộc hội thoại rồi `receiptDao.markDelivered` (L364); chỉ khi **có thay đổi** mới đẩy `MSG_STATE_UPDATED` (L366).
- `deliverOnLogin()` L374–383: `markAllDelivered` hàng loạt cho tin nhận lúc offline; lỗi ở đây **không làm hỏng đăng nhập** (bắt ở L380).
- `readReceipt()` L386–403: `advanceReadCursor` + `markRead` trong cùng transaction.
- `ReceiptDAO.markDelivered()` L68–77: `UPDATE … SET state='DELIVERED' … WHERE message_id=? AND user_id=? AND state='SENT'` (L70) → **đơn điệu**, không bao giờ lùi.
- `ReceiptDAO.markRead()` L82–107: `… r.state IN ('SENT','DELIVERED')` (L87, L99).
- `ReceiptDAO.aggregateStates()` L110–124: `MAX(state + 0)` — ép ENUM thành số thứ tự (SENT=1, DELIVERED=2, READ=3) để nhóm lấy trạng thái cao nhất.

**⑦ `client/network/TlsControlClient.java`**
- `startHeartbeat()` L122–141: `scheduleWithFixedDelay(... request(PING) ..., 15, 15, SECONDS)`; lỗi (timeout 20 s) → `close()` (L136).
- `request()` L148–162: `new CompletableFuture<Packet>().orTimeout(20, SECONDS)` (L150), lưu vào `pending` theo `requestId`; `whenComplete` xóa khỏi map → **không rò bộ nhớ** khi timeout.
- `readLoop()` L186–206: gói có `requestId` khớp `pending` → hoàn thành future; ngược lại là **push** → `listener.onPush`.
- `close()` L219–231: idempotent, đóng socket, dừng `sender` và `heartbeat`, fail mọi future đang chờ, gọi `onDisconnected` đúng 1 lần.

**⑧ `client/ClientApp.java`**
- `onDisconnected()` L265–283: `reconnecting.compareAndSet(false, true)` (L276) → chỉ 1 vòng reconnect; báo UI qua `Platform.runLater` (L277–281); vòng lặp chạy trên `executor` (L282), **không chặn FX Thread**.
- `reconnectLoop()` L286–320:
```java
287    long delayMs = 2_000;
290        Thread.sleep(delayMs);
293          TlsControlClient c = connect();
294          Packet r = c.request(LOGIN_REQUEST, Map.of("username", credUser, "password", credPass)).get(25, SECONDS);
...
314          delayMs = Math.min(delayMs * 2, 30_000);   // exponential backoff, trần 30 s
```

**⑨ `client/ui/ChatMainController.java`**
- `onPush()` L1563–1582: nhận tin → **gửi ngay `MSG_DELIVERED_ACK`** (L1568); `PRESENCE_UPDATE` cập nhật `online`/`lastSeen` (L1572–1579).
- `markReadIfVisible()` L1870–1884: chỉ báo READ khi **đúng hội thoại + cửa sổ đang focus + đang xem tin mới nhất** (L1872), và chỉ gửi nếu `lastRead` tăng (L1881) → không spam.
- `applyState()` L1886–1898: chỉ tiến trạng thái (L1892).
- `onTyping()` L1901–1911 (throttle 3 s), `stopTyping()` L1913–1920, `onTypingIndicator()` L1922–1938 (tự ẩn 5 s).
- `setConnectionLost()` L1959–1966, `onReconnected()` L1969–1983 (xóa typing cũ, reset `lastReadSent`, tải lại hội thoại và trang tin mới nhất).

### 2.4 Liên hệ thực tế Network & Cloud
- **Health check & Idle timeout:** PING/PONG 15 s + server cắt sau 45 s giống **health check của Load Balancer** (AWS ALB/ELB: interval, unhealthy threshold) và **TCP keepalive**. Vì sao không dùng TCP keepalive của OS? Mặc định 2 giờ mới phát hiện, và chỉ biết TCP còn sống chứ không biết **ứng dụng** còn chạy.
- **Exponential Backoff (+ trần):** 2→4→8→16→30 s chống **Thundering Herd** — server khởi động lại, hàng nghìn client không ập vào cùng lúc. (Cloud SDK như AWS dùng thêm **jitter** ngẫu nhiên; dự án chưa thêm jitter → có thể nêu là hướng cải tiến.)
- **Session registry / Sticky session:** `activeSessions` là "bảng định tuyến" userId → kết nối; muốn scale nhiều server cần chuyển sang **Redis Pub/Sub** hoặc message broker.
- **Backpressure:** hàng đợi giới hạn 500 + ngắt slow consumer giống **Kafka consumer lag** / buffer giới hạn của Nginx.
- **Ephemeral vs durable state:** typing chỉ relay (giống presence channel của Pusher/Ably), receipts lưu DB (cần bền).
- **Idempotent, monotonic updates:** `WHERE state='SENT'` giống **conditional write** (DynamoDB `ConditionExpression`) — gói đến trễ/trùng không làm hỏng dữ liệu.
- **Clock skew:** `serverTimeMs` trong PONG để bù lệch đồng hồ — giống tinh thần NTP; mọi thời gian tin nhắn lấy từ server (Server Authoritative Timestamp).

### 2.5 Câu hỏi "hỏi xoáy"
1. **Hỏi:** Rút dây mạng thì sau bao lâu bạn bè thấy Offline? Vì sao không ngay lập tức? — **Đáp:** Không có gói FIN nên server không biết. `PresenceService.scan()` (L53) quét mỗi 10 s, cắt khi > 45 s không PING → tối đa khoảng 55 s. Sau đó `onSessionClosed` (L289) ghi OFFLINE và `announce`.
2. **Hỏi:** Hai luồng cùng gửi gói cho một client có bị trộn dữ liệu không? — **Đáp:** Không. Mọi gói vào `sendQueue` và chỉ luồng `session-writer` ghi, thêm `sendLock` (`ClientSession` L96–125).
3. **Hỏi:** Đăng nhập cùng tài khoản ở 2 máy thì sao? Máy cũ đóng có làm user thành Offline không? — **Đáp:** `activeSessions.compute` đá phiên cũ (`AuthService` L240–246). Phiên cũ đóng thì `activeSessions.remove(uid, s)` trả false (đã thay bằng phiên mới) → không ghi OFFLINE (L292).
4. **Hỏi:** Vì sao reconnect không thử lại ngay liên tục? — **Đáp:** Chống thundering herd và tiết kiệm tài nguyên: `delayMs = Math.min(delayMs * 2, 30_000)` (`ClientApp` L314).
5. **Hỏi:** Làm sao tránh "Đã xem" bị đè thành "Đã nhận" khi gói đến lệch thứ tự? — **Đáp:** DB chỉ cập nhật khi trạng thái cũ thấp hơn (`ReceiptDAO` L70, L87); client cũng so `rank` (`ChatMainController` L1892).
6. **Hỏi:** Typing có lưu DB không? Gõ liên tục có spam server không? — **Đáp:** Không lưu (`ChatService.typing` L340–349). Client throttle tối đa 1 `TYPING_START`/3 s (`onTyping` L1905).
7. **Hỏi:** B offline lúc A gửi tin, khi nào A thấy "Đã nhận"? — **Đáp:** Lúc B đăng nhập, `ControlServer` L223 gọi `chat.deliverOnLogin()` → `markAllDelivered` rồi đẩy `MSG_STATE_UPDATED` cho A (`ChatService` L374–383).

---

## PHẦN 3 — Gọi thoại 1-1 qua UDP

### 3.1 Kiến trúc & sơ đồ luồng

```text
Client A (người gọi)                     Server (CallSignalingService)                Client B (người nhận)
bấm nút Gọi -> CallController.startCall
  VoiceCallManager.open() = DatagramSocket(0) -> cổng UDP ngẫu nhiên pA
CALL_INVITE{callId(UUID), calleeId, callerUdpPort=pA} ->
                                          invite(): kiểm UUID, cổng 1..65535, không tự gọi
                                          B offline?          -> CALL_BUSY{OFFLINE}
                                          A/B đang bận?       -> CALL_BUSY{BUSY}
                                          synchronized: lưu Call, hẹn giờ 45 s
                                          lấy IP A từ kết nối TLS (s.remoteIp())
     <- CALL_INVITE{state:RINGING}        ------------------------------------------>  CALL_INCOMING{caller, callerIp, callerUdpPort}
   "Đang đổ chuông..."                                                                  VoiceCallDialog: [Từ chối] [Nghe máy]
                                                                                        bấm Nghe: open() -> cổng pB
                                          accept() <---------------------------------  CALL_ACCEPT{callId, calleeUdpPort=pB}
                                          hủy hẹn giờ, active=true
     <- CALL_ACCEPT{calleeIp, calleeUdpPort=pB}                    CALL_ACCEPT{state:ACTIVE} ->
start(ipB, pB)                                                                          start(ipA, pA)
   ===================== UDP trực tiếp: [ZVOC | seq | ts | 640 byte PCM] mỗi 20 ms =====================
bấm Kết thúc -> CALL_END -------------->  end(): finish() -> push cho bên kia ------->  CALL_END{HANGUP}
Hết 45 s không nghe máy:                  ringTimeout() -> CALL_END{NO_ANSWER} cho cả 2
Một bên rớt mạng:                         onDisconnect() -> CALL_END{DISCONNECTED}
```

**Trường hợp biên / lỗi:**
| Tình huống | Xử lý | Code |
|---|---|---|
| Người nhận offline | `CALL_BUSY{OFFLINE}` | `CallSignalingService.invite` L103–104 |
| Một trong hai đang gọi (hoặc đang ở phòng họp nhóm) | `CALL_BUSY{BUSY}` | L108 |
| Không ai nghe 45 s | `CALL_END{NO_ANSWER}` | `RING_TIMEOUT_MS` L51, `ringTimeout` L166–175 |
| Hai người bấm Nghe/Hủy cùng lúc | `synchronized(this)` + `remove()` trả true **chỉ 1 lần** | L126–137, L184–198 |
| Rớt mạng giữa cuộc gọi | Server gửi `CALL_END{DISCONNECTED}`; client mất kết nối tự dừng UDP | `onDisconnect` L157–164, `CallController.onConnectionLost` L196 |
| Không có micro/loa | `fail()` → toast thân thiện + tự gửi `CALL_END` | `VoiceCallManager.start` (khối try mở thiết bị), `fail` L333; `CallController.fail` L173 |
| Gói UDP đến trễ/đảo/trùng | So `seq`, bỏ gói cũ | `receiveLoop` L278–281 |
| Mạng chập chờn | Jitter buffer chờ 3 khung; quá 8 khung bỏ khung cũ | L37–38, L287, L301–308 |
| Gói rác / sai định dạng | Bỏ gói sai độ dài hoặc sai magic | L272, L274 |

### 3.2 Thư viện & API

| Thư viện / Class | Dùng để làm gì | Vì sao chọn |
|---|---|---|
| `java.net.DatagramSocket` / `DatagramPacket` | Gửi/nhận âm thanh UDP | Độ trễ thấp, không truyền lại gói mất |
| `new DatagramSocket(0)` | Hệ điều hành chọn cổng trống | Chạy được nhiều client trên cùng 1 máy khi demo; không phải mở cố định 1 cổng |
| `javax.sound.sampled.TargetDataLine` / `SourceDataLine` / `AudioFormat` | Thu micro, phát loa PCM 16 kHz/16-bit/mono | Có sẵn trong JDK; PCM thô không cần codec |
| `java.nio.ByteBuffer` | Ghi/đọc header 12 byte big-endian | Rõ ràng, đúng thứ tự byte mạng |
| `LinkedBlockingDeque` | Jitter buffer mỗi nguồn | Thread-safe giữa luồng nhận và luồng phát; bỏ khung cũ ở đầu (`pollFirst`) |
| `ConcurrentHashMap`, `CopyOnWriteArrayList` | Bảng nguồn âm thanh, danh sách người nhận | Đọc nhiều/ghi ít, không cần khóa |
| `AtomicBoolean` / `AtomicLong` | Cờ đóng, đếm gói | `close()` idempotent; thống kê không cần khóa |
| `ScheduledExecutorService` (server) | Hẹn giờ đổ chuông 45 s | Hủy được bằng `ScheduledFuture.cancel` khi nghe máy |
| `java.util.UUID` | `callId` | Client tự sinh, không trùng, kiểm định dạng ở server |
| JavaFX `Stage` (`VoiceCallDialog`) | Cửa sổ cuộc gọi | UI thống nhất với app |

### 3.3 Code walkthrough

**① `server/service/CallSignalingService.java`** — Server **chỉ báo hiệu**, không chuyển âm thanh (Javadoc L17–20).
- Hai bảng: `calls` (callId → Call) L57, `userCall` (userId → callId) L58 — tra nhanh "ai đang bận".
- `invite()` L91–118:
```java
103    ClientSession calleeSession = sessions.get(callee);
104    if (calleeSession == null) return busy(p, callId, "OFFLINE");
107    synchronized (this) {
108      if (userCall.containsKey(me) || userCall.containsKey(callee) || calls.containsKey(callId)
             || inRoom(me) || inRoom(callee)) return busy(p, callId, "BUSY");
109      call = new Call(callId, me, callee);
110-112  calls.put(...); userCall.put(me,...); userCall.put(callee,...);
113      call.ringTimer = timers.schedule(() -> ringTimeout(callId), RING_TIMEOUT_MS, MILLISECONDS);
114    }
116    calleeSession.send(... CALL_INCOMING ... s.remoteIp(), r.callerUdpPort() ...);
```
  `synchronized` gói **kiểm tra + đặt chỗ** thành một bước nguyên tử → hai người cùng gọi B một lúc thì chỉ một người thành công. IP người gọi lấy từ **socket TLS** (`ClientSession.remoteIp()` L205–211), client không tự khai được.
- `accept()` L121–139: kiểm `call.calleeId == me`, hủy `ringTimer` (L135), đẩy `CALL_ACCEPT` kèm IP + cổng của B cho A (L136).
- `ringTimeout()` L166–175, `finish()` L184–189, `remove()` L192–198: `calls.remove(call.id, call)` chỉ thành công 1 lần → kết thúc không bao giờ báo 2 lần.
- `onDisconnect()` L157–164: bỏ qua nếu user đã đăng nhập lại ở phiên mới (L160).

**② `client/media/VoiceCallManager.java`**
- Hằng số L33–38: `AudioFormat(16000, 16, 1, true, false)`, `FRAME_BYTES = 640` (20 ms), `HEADER_BYTES = 12`, `MAGIC = 0x5A564F43` ("ZVOC"), `JITTER_FRAMES = 3`, `MAX_QUEUED_FRAMES = 8`.
- `open()` L146: `new DatagramSocket(0)` trả cổng để gửi trong INVITE/ACCEPT.
- `start(String ip, int port)` L161 → `start(List<InetSocketAddress>)` L171: mở micro + loa, tạo 3 luồng `voice-capture`, `voice-receive`, `voice-playback`.
- `captureLoop()` L226–255 (luồng gửi):
```java
233        int n = mic.read(pcm, 0, FRAME_BYTES);      // chặn ~20 ms -> tự giữ nhịp
239        if (muted) continue;                         // vẫn đọc mic để giữ nhịp
240        ByteBuffer.wrap(pkt).putInt(MAGIC).putInt(thisSeq).putInt(ms).put(pcm, 0, FRAME_BYTES);
241        for (InetSocketAddress peer : peers) {
243            s.send(new DatagramPacket(pkt, pkt.length, peer));
246            ... catch: bỏ qua lỗi tạm (Windows "port unreachable")
```
- `receiveLoop()` L257–290 (luồng nhận): kiểm độ dài 652 byte (L272) + magic (L274); mỗi nguồn (`dp.getSocketAddress()`) có `Stream` riêng (L277); `seq - st.last <= 0` → bỏ gói cũ (L278); đầy quá 8 khung thì `pollFirst()` bỏ khung cũ (L287) → **giữ độ trễ thấp thay vì dồn tiếng**. Giới hạn 32 nguồn (L276) chống tràn bộ nhớ do gói rác.
- `playLoop()` L293–329 (luồng phát): nguồn nào đủ 3 khung mới "primed" (L301–302), hụt khung thì chờ đệm lại (L306–308); cộng mẫu PCM các nguồn rồi **cắt ngưỡng 16-bit** (L318) — dùng cho cả gọi nhóm. `spk.write` chặn nên tự giữ nhịp 20 ms.
- `fail()` L333 (`failed.compareAndSet`, báo lỗi tối đa 1 lần) và `close()` L342–357: đóng socket để **đánh thức** `receive()` đang chặn, `interrupt` + `join(800)` từng luồng; micro/loa được đóng trong `finally` của từng luồng (L252–253, L326–327) → không rò thiết bị âm thanh.

**③ `client/ui/CallController.java`** (mọi hàm chạy trên FX Thread)
- `startCall()` L45–77: mở socket + gửi `CALL_INVITE` qua `app.async` (luồng nền); nếu người dùng đã cúp trước khi server trả lời thì gửi `CALL_END` bù (L64–66).
- `onPush()` L82–106: xử lý `CALL_INCOMING` / `CALL_ACCEPT` / `CALL_REJECT` / `CALL_END`.
- `begin()` L118–128: lỗi thiết bị từ luồng nền được đưa về FX bằng `Platform.runLater` (L121).
- `connect()` L160–170: `m.start(ip, port)` chạy trên `app.executor()` vì mở thiết bị âm thanh có thể chậm.
- `release()` L185–193: `app.executor().execute(m::close)` (L192) — `close()` có `join` nên **không được chạy trên FX Thread** (UI sẽ đơ).

### 3.4 Liên hệ thực tế Network & Cloud
- **VoIP/WebRTC thu nhỏ:** Port 5000 đóng vai **signaling server** (như SIP / WebRTC signaling), UDP đóng vai **RTP media** (header có `seq` + `timestamp` y như RTP).
- **NAT Traversal / STUN / TURN:** Server lấy **IP công khai thấy từ socket** (`remoteIp()`) — giống STUN cho biết địa chỉ public. Trong LAN/VPN (Radmin) hai bên gửi thẳng được. Qua NAT thật (2 mạng nhà khác nhau) có thể thất bại → ngoài đời cần **UDP hole punching** hoặc **TURN relay**. Dự án chọn P2P để server không gánh băng thông âm thanh.
- **Jitter buffer, packet loss concealment, playout delay:** đúng các khái niệm QoS của VoIP; 3 khung × 20 ms = ~60 ms trễ thêm, đổi lấy tiếng mượt.
- **Bandwidth:** 640 B × 50 gói/s ≈ 32 KB/s ≈ 256 kbps mỗi chiều (PCM không nén). Thực tế dùng codec Opus (~24–32 kbps) — hướng cải tiến.
- **Security group / firewall:** cổng UDP ngẫu nhiên → phải cho phép Java qua Windows Firewall (giống mở UDP range trong Security Group của cloud).

### 3.5 Câu hỏi "hỏi xoáy"
1. **Hỏi:** Vì sao âm thanh đi UDP mà không đi TCP qua server? — **Đáp:** TCP truyền lại gói mất → trễ dồn, âm thanh giật lâu; UDP mất gói chỉ nấc 20 ms. Đi P2P để server không tốn băng thông (`CallSignalingService` Javadoc L17–20).
2. **Hỏi:** Server lấy IP của người gọi từ đâu? Client khai sai được không? — **Đáp:** Từ socket TLS (`ClientSession.remoteIp()` L205), không lấy từ payload. Client chỉ khai cổng, và cổng được kiểm 1..65535 (`requirePort` L218).
3. **Hỏi:** Hai người cùng gọi một người thì sao? — **Đáp:** Đoạn kiểm-bận-rồi-đặt-chỗ nằm trong `synchronized (this)` (L107–114), người đến sau nhận `CALL_BUSY{BUSY}`.
4. **Hỏi:** Gói UDP đến sai thứ tự xử lý thế nào? — **Đáp:** So `seq` với `st.last`, nhỏ hơn hoặc bằng thì bỏ và tăng `dropped` (`VoiceCallManager.receiveLoop` L278–281). Phép trừ `seq - last` vẫn đúng khi số nguyên tràn vòng.
5. **Hỏi:** Jitter buffer là gì, của bạn chờ bao nhiêu? — **Đáp:** Đệm vài khung trước khi phát để san đều độ trễ dao động. Chờ 3 khung (~60 ms, `JITTER_FRAMES` L37); quá 8 khung thì bỏ khung cũ (L38, L287) để không trễ dần.
6. **Hỏi:** Tắt mic thì sao vẫn đọc micro? — **Đáp:** Để giữ nhịp 20 ms của vòng lặp và `seq` tăng đều; chỉ không gửi gói (`captureLoop` L238–239).
7. **Hỏi:** Ứng dụng đóng đột ngột có để lại micro bị chiếm không? — **Đáp:** Không. `close()` đóng socket, interrupt + join các luồng (L342–357); micro/loa đóng trong `finally` từng luồng.

> Mở rộng (nếu bị hỏi): gọi nhóm dùng lại `VoiceCallManager` theo kiểu **mesh** (`setPeers` L199, trộn tiếng ở `playLoop`), báo hiệu bằng `server/service/GroupCallService.java`.

---

## PHẦN 4 — Chia sẻ màn hình (Relay + PiP)

### 4.1 Kiến trúc & sơ đồ luồng

```text
Client A (người phát)                       Server                                      Client B (người xem)
bấm "Chia sẻ màn hình" -> ScreenShareController.startOwn
  robotSource()  (kiểm tra chụp được màn hình TRƯỚC)
SCREEN_SHARE_START{conv} -- :5000 ----->  ScreenShareService.start(): kiểm thành viên,
                                            mỗi người 1 nơi, tối đa 4 người / hội thoại
     <- SCREEN_SHARE_STATE{sharing:true}    broadcast ------------------------------------> SCREEN_SHARE_STATE{sharerId,...}
openScreenPush(conv) -- :5001 [ZLCH|0x04|{token,conv}] ->                                  banner "A đang chia sẻ" [Xem]
                                          BinaryMediaServer.handle -> attachPusher()           bấm Xem -> openScreenSubscribe(conv, sharerId)
     <- {"status":"OK"}                                                  [ZLCH|0x05|{token,conv,sharerId}] -- :5001 --
ScreenShareManager.loop (6 FPS):          subscribeTarget()+subscribe() -> Subscriber(queue=2)
  Robot.createScreenCapture                                                              --> {"status":"OK"}
  encodeJpeg(≤1280px, q=0.60)
  push.send([len|JPEG]) ----------------> pushLoop: kiểm len ≤ 1.5MB + FF D8 FF
  onFrame -> PiP preview (cục bộ)          relay(): offer() vào hàng đợi từng người xem
                                           (đầy -> bỏ khung CŨ NHẤT)
                                          subscribeLoop: next(1 s) -> [len|JPEG] ---------> readFrame() -> ScreenShareViewerPane.offerFrame
bấm Dừng / đóng PiP -> SCREEN_SHARE_STOP
  push.close(): gửi len=0               stopShare(): Subscriber.close() -> END -> len=0 ---> readFrame()=null -> đóng cửa sổ
                                           broadcast SCREEN_SHARE_STATE{sharing:false} ---> banner biến mất
```

**Trường hợp biên / lỗi:**
| Tình huống | Xử lý | Code |
|---|---|---|
| Người xem mạng chậm | Mỗi người xem có hàng đợi **2 khung**, đầy thì bỏ khung cũ nhất → không làm chậm người phát hay người xem khác | `Subscriber.offer` L36–39, `CAPACITY` L30 |
| Máy người xem giải mã chậm | Chỉ giữ **1 khung mới nhất** chờ vẽ (`AtomicReference.getAndSet`) | `ScreenShareViewerPane.offerFrame` L67–69 |
| Người phát gửi khung quá lớn / không phải JPEG | Server ngắt kênh đẩy → dừng phiên | `BinaryMediaServer.pushLoop` L159–168, `MAX_SCREEN_FRAME` L68 |
| Người phát rớt mạng (Port 5000 hoặc 5001) | `pusherEnded()` / `onDisconnect()` → `stopShare()` → mọi người xem nhận kết thúc | `ScreenShareService` L126–131, L151–153 |
| Người ngoài hội thoại cố xem | `ERR_CHAT_001` | `subscribeTarget` L160, `requireMember` L221 |
| Đăng ký xem đúng lúc phiên dừng | Kiểm lại sau khi thêm → `ERR_CHAT_003` | `subscribe` L170–173 |
| Máy không cho chụp màn hình (headless/quyền) | Báo lỗi **trước** khi gửi START | `ScreenShareController.startOwn` L81, `ScreenShareManager.robotSource` L40 |
| START thành công nhưng mở kênh 5001 thất bại | Tự gửi `SCREEN_SHARE_STOP` để giải phóng chỗ | `startOwn` L88–90 |

### 4.2 Thư viện & API

| Thư viện / Class | Dùng để làm gì | Vì sao chọn |
|---|---|---|
| `java.awt.Robot.createScreenCapture` | Chụp toàn màn hình | Có sẵn trong JDK, chạy được trên Windows không cần native lib |
| `javax.imageio.ImageIO` + `ImageWriteParam` | Nén JPEG chất lượng 0.60 | Nén ảnh màn hình còn ~35–70 KB/khung, chỉnh được chất lượng |
| `java.awt.Graphics2D` + `RenderingHints` | Thu nhỏ ≤ 1280 px (bilinear) | Giảm băng thông, giữ tỷ lệ |
| `SSLSocket` Port 5001 + `DataOutputStream/DataInputStream` | Khung `[int32 len | JPEG]` | Length-prefix framing đơn giản, TCP bảo đảm đủ byte |
| `ArrayBlockingQueue(2)` | Hàng đợi khung mỗi người xem | Có giới hạn → latest-frame-wins |
| `CopyOnWriteArrayList` | Danh sách người xem của 1 phiên | Relay lặp liên tục, thêm/bớt người xem hiếm |
| `ConcurrentHashMap<Key, Share>` | Phiên theo (hội thoại, người phát) | Truy cập từ luồng :5000 và :5001 cùng lúc |
| `Executors.newCachedThreadPool` (`screenExecutor`) | Mỗi kết nối chia sẻ sống lâu một luồng | Tách khỏi `mediaExecutor` (16 luồng upload/download) để không bị chiếm hết |
| `AtomicReference<byte[]>` | Giữ khung mới nhất chờ vẽ ở client | Bỏ qua khung cũ không cần khóa |
| JavaFX `Stage(StageStyle.TRANSPARENT)`, `setAlwaysOnTop`, `ImageView` | Cửa sổ PiP nổi, cửa sổ xem | PiP không viền, luôn nổi trên cùng |

### 4.3 Code walkthrough

**① `shared/protocol/BinaryHeader.java`** — `MAGIC = 0x5A4C4348` ("ZLCH") L19, `MAX_HEADER_LEN = 8192` L20, `OpCode` L23–28 gồm `SCREEN_FRAME_PUSH(0x04)` và `SCREEN_FRAME_SUBSCRIBE(0x05)`; `readFrom()` L58–63 từ chối header dài bất thường.

**② `server/service/ScreenShareService.java`**
- `Subscriber` L28–56 — trái tim của **latest-frame-wins**:
```java
30    static final int CAPACITY = 2;
32    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(CAPACITY);
36    public void offer(byte[] frame) {
37      if (closed) return;
38      while (!queue.offer(frame)) queue.poll();   // đầy -> bỏ khung cũ nhất, KHÔNG chặn người phát
39    }
42    public byte[] next(long timeoutMs) { return queue.poll(timeoutMs, MILLISECONDS); }
47    public void close() { closed = true; queue.clear(); queue.offer(END); }  // END = mảng rỗng báo kết thúc
```
- `start()` L96–115: trong `synchronized (this)` kiểm idempotent, "mỗi người chỉ phát 1 nơi" (L107), tối đa `MAX_SHARERS = 4` (L84, L110).
- `attachPusher()` L136–144: chỉ đúng người phát; `synchronized (sh)` chặn mở 2 kênh đẩy (L139–141).
- `relay()` L146–148: chỉ là vòng `offer` → chi phí O(số người xem), không chặn.
- `subscribeTarget()` L159–165 + `subscribe()` L167–175 (kiểm lại chống race L170).
- `stopShare()` L183–200: `shares.remove(key, sh)` chỉ đúng 1 lần (L184) → đóng mọi `Subscriber`, đóng kết nối người phát, báo `SCREEN_SHARE_STATE{sharing:false}`.

**③ `server/network/BinaryMediaServer.java`**
- Hai pool L52–67: `mediaExecutor` (cố định 16 luồng cho upload/download) và `screenExecutor` (cached, cho kết nối chia sẻ sống lâu).
- `handle()` L104–144: đọc `BinaryHeader`, kiểm `transferToken`, rẽ nhánh 0x04/0x05 và **giao socket** cho `screenExecutor` (`handedOver = true` để `finally` không đóng nhầm).
- `pushLoop()` L151–177:
```java
157        int len = d.readInt();
158        if (len == 0) break;                                   // người phát chủ động dừng
159        if (len < 0 || len > MAX_SCREEN_FRAME) { ... break; }  // 1.5 MB
164        d.readFully(frame);
165        if (len < 3 || frame[0]!=0xFF || frame[1]!=0xD8 || frame[2]!=0xFF) { ... break; } // phải là JPEG
169        screen.relay(share, frame);
...    finally { screen.pusherEnded(share); closeQuietly(sock); }
```
- `subscribeLoop()` L180–205: `setSoTimeout(0)` (L182, kết nối sống lâu), `sub.next(1_000)` (chờ tối đa 1 s để còn kiểm `sock.isClosed()`), gặp `END` thì ghi `0` và thoát; `finally` gọi `unsubscribe` + đóng socket → không rò người xem "ma".

**④ `client/media/ScreenShareManager.java`**
- Hằng số L29–32: `FPS = 6`, `FRAME_INTERVAL_MS = 166`, `MAX_WIDTH = 1280`, `JPEG_QUALITY = 0.60f`.
- `robotSource()` L40: tạo `Robot`; lỗi (headless) đổi thành `IOException` thân thiện.
- `encodeJpeg()` L53–85: thu nhỏ giữ tỷ lệ, chuyển `TYPE_INT_RGB` (JPEG không có alpha), `writer.dispose()` trong `finally`.
- `loop()` L117–139:
```java
121        byte[] jpeg = encodeJpeg(source.capture(), MAX_WIDTH, JPEG_QUALITY);
122        push.send(jpeg);                       // gửi Server
125        if (cb != null) cb.accept(jpeg);       // CÙNG khung đó cho PiP cục bộ
126        long sleep = FRAME_INTERVAL_MS - (System.nanoTime() - t0) / 1_000_000;
127        if (sleep > 0) Thread.sleep(sleep);    // giữ đúng 6 FPS, trừ thời gian đã chụp + nén
...    finally { push.close(); }               // luôn gửi len=0 + đóng socket
```

**⑤ `client/network/TlsBinaryClient.java`**
- `ScreenPush` L213–245: `send()` và `close()` đều `synchronized` (L222, L230) → luồng chụp và luồng đóng không ghi xen nhau; `close()` gửi `0` báo dừng.
- `ScreenSubscription.readFrame()` L258–269: `len == 0` → `null` (hết phiên); `EOFException`/`SocketException` cũng trả `null` → khi `close()` từ luồng khác thì luồng đọc thoát êm.

**⑥ `client/ui/ScreenShareController.java`**
- `startOwn()` L74–109: phần chậm (chụp thử, `SCREEN_SHARE_START`, mở kênh 5001) chạy nền trong `app.async`; phần UI (tạo PiP, `manager.setOnFrame(preview::offerFrame)`, `manager.start()`, `preview.show()`) chạy trên FX Thread (L99–106).
- `watch(conv, s)` L149–185: giữ chỗ `viewers.put(key, null)` để chặn mở trùng; luồng nền `for (f; (f = sub.readFrame()) != null; ) pane.offerFrame(f);` rồi `Platform.runLater` đóng cửa sổ khi hết phiên.
- `onState()` L225: cập nhật danh sách người phát, đóng cửa sổ xem khi người đó dừng.

**⑦ `client/ui/ScreenShareSelfPreviewStage.java` — cửa sổ xem trước cục bộ (PiP)**
- `new Stage(StageStyle.TRANSPARENT)` L43, `setAlwaysOnTop(true)` L118, kéo thả bằng thanh tiêu đề L76–83, kích thước ảnh cố định L86–90 (tránh ảnh to làm phình cửa sổ).
- **Không tải ngược từ Server:** nhận đúng mảng JPEG vừa gửi qua `ScreenShareManager.setOnFrame` → tiết kiệm băng thông, không trễ.
- `offerFrame()` L181–183 + `decodeLatest()` L185–200:
```java
182    if (pending.getAndSet(jpeg) == null) Platform.runLater(this::decodeLatest); // chỉ xếp 1 lần runLater
186    byte[] f = pending.getAndSet(null);
187    if (f == null || compact) { fpsFrames++; return; }  // thu gọn: bỏ giải mã cho nhẹ máy
191    Image img = new Image(new ByteArrayInputStream(f));
195    if (now - fpsWindowStart >= 1_000_000_000L) fps.setText(... + " FPS");
```
- `hide()` L203 (ẩn nhưng **vẫn chia sẻ**) khác `close()` L208 (đóng hẳn, giải phóng ảnh).

**⑧ `client/ui/ScreenShareViewerPane.java`** — cùng kỹ thuật `AtomicReference` (L29, L67–76) cho cửa sổ người xem; đóng cửa sổ gọi `onClosed` → đóng `ScreenSubscription`.

### 4.4 Liên hệ thực tế Network & Cloud
- **SFU / Media Relay:** server nhận 1 luồng và phát cho N người xem (giống **SFU** của Zoom/Google Meet, hoặc **TURN relay**). Người phát chỉ upload 1 lần dù có bao nhiêu người xem — khác mesh P2P (upload N lần).
- **Backpressure & Latest-Frame-Wins:** hàng đợi 2 khung + bỏ khung cũ = chiến lược **drop-oldest** của streaming thời gian thực; giống **conflation** trong hệ thống tài chính (chỉ cần giá mới nhất). Người xem chậm không gây **head-of-line blocking** cho người khác.
- **Adaptive quality (đơn giản):** cố định 6 FPS, ≤ 1280 px, JPEG 0.6 (~35–70 KB/khung → ~2–3 Mbps). Hệ thống thật dùng codec video (H.264/VP8) + **ABR** tùy băng thông.
- **Tách control plane / data plane:** START/STOP qua :5000, khung hình qua :5001.
- **Input validation ở biên:** kiểm kích thước + magic bytes JPEG ở server (giống WAF / giới hạn body trên API Gateway).
- **Bulkhead pattern:** `screenExecutor` tách khỏi `mediaExecutor` → kết nối chia sẻ lâu không "ăn" hết luồng upload/download.

### 4.5 Câu hỏi "hỏi xoáy"
1. **Hỏi:** Sao chia sẻ màn hình đi qua server (relay) mà gọi thoại lại đi P2P? — **Đáp:** Màn hình phát cho **nhiều** người xem; relay giúp người phát chỉ upload 1 lần và người xem không cần mở cổng/NAT. Âm thanh 1-1 nhỏ, cần trễ thấp nhất nên đi thẳng UDP. Khung JPEG cần nguyên vẹn nên dùng TCP.
2. **Hỏi:** Một người xem mạng yếu có làm cả phòng bị lag không? — **Đáp:** Không. Mỗi người xem có `Subscriber` hàng đợi 2 khung; đầy thì bỏ khung cũ (`ScreenShareService` L36–39). `relay()` (L146) không bao giờ chặn.
3. **Hỏi:** Kẻ xấu gửi khung 2 GB để làm server tràn RAM? — **Đáp:** `pushLoop` từ chối `len > MAX_SCREEN_FRAME` (1.5 MB) và khung không bắt đầu bằng `FF D8 FF` (`BinaryMediaServer` L68, L159–168), rồi ngắt phiên.
4. **Hỏi:** Cửa sổ PiP lấy hình từ đâu? Có tải lại từ server không? — **Đáp:** Không tải lại. `ScreenShareManager.loop` gửi cùng mảng JPEG cho `onFrame` (L125) → `ScreenShareSelfPreviewStage.offerFrame` (L181). Thu gọn thì bỏ giải mã (L187).
5. **Hỏi:** Vì sao dùng `AtomicReference.getAndSet` khi vẽ ảnh? — **Đáp:** Luồng mạng đưa khung nhanh hơn FX vẽ; chỉ giữ khung mới nhất và chỉ xếp 1 lệnh `Platform.runLater` khi trước đó trống (L182) → không dồn hàng nghìn tác vụ lên FX Thread.
6. **Hỏi:** Người phát rớt mạng thì người xem bị treo màn hình không? — **Đáp:** Không. `pushLoop` `finally` → `pusherEnded` → `stopShare` (L151–153, L183–200) đóng mọi `Subscriber` → `subscribeLoop` ghi `0` → `readFrame()` trả `null` → client đóng cửa sổ.
7. **Hỏi:** Vì sao giới hạn 6 FPS và 1280 px? — **Đáp:** Cân bằng độ mượt và băng thông qua VPN: ~50 KB × 6 ≈ 300 KB/s mỗi người xem (`ScreenShareManager` L29–32).

---

## PHẦN 5 — Checklist demo 5 phút

**Chuẩn bị trước buổi bảo vệ (không tính vào 5 phút):**
- [ ] Máy Server: MySQL chạy; Radmin VPN bật, IP `26.50.180.65` (kiểm bằng `ipconfig`).
- [ ] Nếu IP Radmin đổi: `set CHAT_CERT_PASSWORD=...` rồi `scripts\gen-certs.bat <IP mới>`, commit `client/certs/server.crt` mới, máy khách `git pull`.
- [ ] Mở PowerShell: `.\scripts\run-server.ps1` → thấy log `ControlServer listening on port 5000 (TLS 1.2/1.3)` và `BinaryMediaServer listening on port 5001`.
- [ ] Máy khách (cùng mạng Radmin): `git pull` → `.\scripts\run-client.ps1`; Windows hỏi Firewall cho Java → **Allow** (Private + Public).
- [ ] Hai tài khoản đã kết bạn và có sẵn 1 hội thoại 1-1.

**Kịch bản trên sân khấu:**

| Phút | Thao tác | Nói gì / chứng minh gì |
|---|---|---|
| 0:00 | Chỉ cửa sổ log Server (2 dòng "TLS 1.2/1.3") | **TLS:** server chỉ bật TLS 1.2/1.3 (`SslContextFactory.PROTOCOLS`). Client chỉ tin `server.crt`, kiểm SAN chứa IP Radmin. |
| 0:30 | (Tùy chọn) Mở `client/certs/server.crt` bằng Windows Certificate Viewer → tab Details → Subject Alternative Name | Thấy `IP Address=26.50.180.65` → giải thích hostname verification chống MITM. |
| 1:00 | Đăng nhập máy A, rồi máy B | **Presence:** bên A thấy B chuyển chấm xanh (`PRESENCE_UPDATE`). |
| 1:30 | B gõ phím trong hội thoại | **Typing:** A thấy "B đang soạn tin..." rồi tự tắt khi ngừng gõ. |
| 2:00 | A gửi tin; B chưa mở hội thoại → B mở hội thoại | **Receipts:** "Đã gửi" → "Đã nhận" (B tự gửi `MSG_DELIVERED_ACK`) → "Đã xem" khi B mở. |
| 2:30 | Trên máy B: tắt Radmin (hoặc ngắt Wi-Fi) ~10 s rồi bật lại | **Auto-Reconnect:** B hiện thanh đỏ "Mất kết nối - Đang kết nối lại...", sau 2–4 s nối lại, toast "Đã kết nối lại". Nói về backoff 2→4→8→…30 s. |
| 3:15 | A bấm nút gọi trong hội thoại 1-1, B bấm "Nghe máy", nói thử vài câu, bấm Tắt mic | **Voice UDP:** báo hiệu qua 5000 (`CALL_INVITE/INCOMING/ACCEPT`), âm thanh đi thẳng UDP; nói về jitter buffer 3 khung. |
| 4:00 | A bấm "Kết thúc" | B nhận `CALL_END` → cửa sổ đóng. (Nếu còn thời gian: gọi máy đang offline → toast "hiện không online" = `CALL_BUSY{OFFLINE}`.) |
| 4:15 | A bấm "Chia sẻ màn hình" | **Screen Share:** góc phải máy A hiện **PiP** (đếm FPS ~6). Máy B hiện banner "A đang chia sẻ màn hình" → bấm **Xem** → cửa sổ xem. |
| 4:45 | Trên PiP bấm "Dừng chia sẻ" | Cửa sổ xem bên B tự đóng, banner biến mất → `stopShare()` → `SCREEN_SHARE_STATE{sharing:false}`. |

**Phương án dự phòng khi vấp:**
- Máy khách không kết nối được: thử `ping 26.50.180.65`; nếu lỗi `No subject alternative names` → IP đổi, phải tạo lại cert. Bất đắc dĩ thì chạy 2 client trên **cùng máy Server** (`.\scripts\run-client.ps1 -ServerHost localhost`) — mọi tính năng trên vẫn chạy (UDP dùng `DatagramSocket(0)` nên 2 client cùng máy không đụng cổng).
- Gọi được nhưng không nghe tiếng: kiểm Windows Firewall cho Java (UDP), kiểm micro mặc định của Windows.
- Lỗi `Address already in use` khi chạy Server: đã có Server chạy sẵn → `netstat -ano | findstr :5000` rồi tắt PID đó.
