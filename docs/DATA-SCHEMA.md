# Data Schema & Persistence Contracts — ZaloChat Java

## 1. Cấu hình kết nối MySQL & HikariCP
- **Hệ quản trị:** MySQL 8.0+ (InnoDB engine).
- **Character Set bắt buộc:** `utf8mb4` / `utf8mb4_unicode_ci` (hỗ trợ đầy đủ Emoji 4-byte).
- **JDBC URL mẫu:**
```text
jdbc:mysql://localhost:3306/zalochat?useUnicode=true&characterEncoding=UTF-8&connectionCollation=utf8mb4_unicode_ci&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true
```
- **HikariCP Pool Settings (`DbPool.java`):**
  - `maximumPoolSize = 20`, `minimumIdle = 5`, `connectionTimeout = 10000` ms, `connectionInitSql = "SET NAMES utf8mb4"`.

## 2. Full MySQL DDL (8 Bảng cốt lõi + bảng 9 `friendships`)
```sql
CREATE DATABASE IF NOT EXISTS zalochat
  CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE zalochat;

-- 1. Tài khoản & Trạng thái Presence
CREATE TABLE users (
  user_id        BIGINT AUTO_INCREMENT PRIMARY KEY,
  username       VARCHAR(50)  NOT NULL UNIQUE,
  email          VARCHAR(120) NOT NULL UNIQUE,
  password_hash  VARCHAR(100) NOT NULL,
  display_name   VARCHAR(100) NOT NULL,
  avatar_url     VARCHAR(255) DEFAULT NULL,
  status         ENUM('ONLINE','OFFLINE','BUSY') DEFAULT 'OFFLINE',
  last_seen_at   BIGINT DEFAULT NULL,
  is_verified    TINYINT(1) DEFAULT 0,
  created_at     BIGINT NOT NULL,
  INDEX idx_users_username (username),
  INDEX idx_users_status (status)
) ENGINE=InnoDB;

-- 2. Mã xác thực OTP qua Email (băm BCrypt)
CREATE TABLE otp_codes (
  otp_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  email          VARCHAR(120) NOT NULL,
  otp_hash       VARCHAR(100) NOT NULL,
  purpose        ENUM('REGISTER','RESET_PASSWORD') NOT NULL,
  expires_at     BIGINT NOT NULL,
  attempts       INT DEFAULT 0,
  is_used        TINYINT(1) DEFAULT 0,
  created_at     BIGINT NOT NULL,
  INDEX idx_otp_email_purpose (email, purpose, expires_at)
) ENGINE=InnoDB;

-- 3. Hội thoại (P2P & Group)
CREATE TABLE conversations (
  conversation_id BIGINT AUTO_INCREMENT PRIMARY KEY,
  type            ENUM('P2P','GROUP') NOT NULL,
  name            VARCHAR(120) DEFAULT NULL,
  p2p_pair_key    VARCHAR(64)  DEFAULT NULL UNIQUE, -- "minUserId:maxUserId"
  owner_id        BIGINT DEFAULT NULL,
  multicast_addr  VARCHAR(45)  DEFAULT NULL,        -- VD: "239.1.1.1:8000"
  created_at      BIGINT NOT NULL,
  updated_at      BIGINT NOT NULL,
  FOREIGN KEY (owner_id) REFERENCES users(user_id) ON DELETE SET NULL,
  INDEX idx_conv_updated (updated_at DESC)
) ENGINE=InnoDB;

-- 4. Thành viên hội thoại & Phân quyền
CREATE TABLE conversation_members (
  conversation_id  BIGINT NOT NULL,
  user_id          BIGINT NOT NULL,
  role             ENUM('OWNER','ADMIN','MEMBER') DEFAULT 'MEMBER',
  joined_at        BIGINT NOT NULL,
  last_read_msg_id BIGINT DEFAULT 0,
  PRIMARY KEY (conversation_id, user_id),
  FOREIGN KEY (conversation_id) REFERENCES conversations(conversation_id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE,
  INDEX idx_cm_user (user_id, conversation_id)
) ENGINE=InnoDB;

-- 5. Tin nhắn (Idempotent theo sender_id + client_msg_id)
CREATE TABLE messages (
  message_id      BIGINT AUTO_INCREMENT PRIMARY KEY,
  client_msg_id   CHAR(36) NOT NULL,
  conversation_id BIGINT   NOT NULL,
  sender_id       BIGINT   NOT NULL,
  msg_type        ENUM('TEXT','IMAGE','VIDEO','SOUND','FILE','SYSTEM') NOT NULL,
  content         TEXT     CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
  server_time_ms  BIGINT   NOT NULL,
  is_deleted      TINYINT(1) DEFAULT 0,
  UNIQUE KEY uk_client_msg (sender_id, client_msg_id),
  FOREIGN KEY (conversation_id) REFERENCES conversations(conversation_id) ON DELETE CASCADE,
  FOREIGN KEY (sender_id) REFERENCES users(user_id) ON DELETE CASCADE,
  INDEX idx_msg_conv_id (conversation_id, message_id DESC),
  INDEX idx_msg_conv_time (conversation_id, server_time_ms DESC),
  FULLTEXT INDEX ft_msg_content (content)
) ENGINE=InnoDB;

-- 6. Metadata tệp đính kèm (File, Image, Video, Sound)
CREATE TABLE message_attachments (
  attachment_id   CHAR(36) PRIMARY KEY,
  message_id      BIGINT DEFAULT NULL,
  uploader_id     BIGINT NOT NULL,
  original_name   VARCHAR(255) NOT NULL,
  mime_type       VARCHAR(100) NOT NULL,
  file_size_bytes BIGINT NOT NULL,
  sha256_checksum CHAR(64) NOT NULL,
  storage_path    VARCHAR(512) NOT NULL,
  thumbnail_path  VARCHAR(512) DEFAULT NULL,
  duration_ms     INT DEFAULT NULL,
  width           INT DEFAULT NULL,
  height          INT DEFAULT NULL,
  created_at      BIGINT NOT NULL,
  FOREIGN KEY (message_id) REFERENCES messages(message_id) ON DELETE CASCADE,
  FOREIGN KEY (uploader_id) REFERENCES users(user_id) ON DELETE CASCADE,
  INDEX idx_att_msg (message_id)
) ENGINE=InnoDB;

-- 7. Biểu tượng cảm xúc (Reactions)
CREATE TABLE message_reactions (
  message_id      BIGINT NOT NULL,
  user_id         BIGINT NOT NULL,
  emoji_code      VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL, -- bắt buộc _bin: unicode_ci coi mọi emoji ngoài BMP là bằng nhau
  created_at      BIGINT NOT NULL,
  PRIMARY KEY (message_id, user_id, emoji_code),
  FOREIGN KEY (message_id) REFERENCES messages(message_id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE
) ENGINE=InnoDB;

-- 8. Trạng thái nhận / đọc tin nhắn (Monotonic State)
CREATE TABLE message_receipts (
  message_id      BIGINT NOT NULL,
  user_id         BIGINT NOT NULL,
  state           ENUM('SENT','DELIVERED','READ') NOT NULL DEFAULT 'SENT',
  updated_at      BIGINT NOT NULL,
  PRIMARY KEY (message_id, user_id),
  FOREIGN KEY (message_id) REFERENCES messages(message_id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE,
  INDEX idx_receipt_user_state (user_id, state)
) ENGINE=InnoDB;

-- 9. Kết bạn (Phiên 1). Cặp chuẩn hóa user_low_id < user_high_id nên mỗi cặp chỉ có đúng 1 dòng dù ai mời trước.
CREATE TABLE IF NOT EXISTS friendships (
  user_low_id   BIGINT NOT NULL,
  user_high_id  BIGINT NOT NULL,
  requester_id  BIGINT NOT NULL,                       -- người gửi lời mời (= user_low_id hoặc user_high_id)
  status        ENUM('PENDING','ACCEPTED') NOT NULL DEFAULT 'PENDING',
  created_at    BIGINT NOT NULL,
  updated_at    BIGINT NOT NULL,
  PRIMARY KEY (user_low_id, user_high_id),
  CONSTRAINT chk_friend_order CHECK (user_low_id < user_high_id),
  FOREIGN KEY (user_low_id) REFERENCES users(user_id) ON DELETE CASCADE,
  FOREIGN KEY (user_high_id) REFERENCES users(user_id) ON DELETE CASCADE,
  FOREIGN KEY (requester_id) REFERENCES users(user_id) ON DELETE CASCADE,
  INDEX idx_friend_high (user_high_id, status)
) ENGINE=InnoDB;
```
*(Server tự tạo bảng này khi khởi động bằng `FriendDAO.ensureFriendshipSchema()` — `CREATE TABLE IF NOT EXISTS`, DB cũ không mất dữ liệu. Lời mời dùng `INSERT IGNORE` rồi `SELECT ... FOR UPDATE` trên dòng của cặp để hai người mời chéo cùng lúc vẫn chỉ ra một dòng.)*

## 3. Các mẫu truy vấn SQL bắt buộc (Critical Query Patterns)

### 3.1 Chống race condition khi xác thực OTP (`OtpDAO`)
```sql
SELECT otp_id, otp_hash, expires_at, attempts
FROM otp_codes
WHERE email = ? AND purpose = ? AND is_used = 0
ORDER BY otp_id DESC LIMIT 1
FOR UPDATE;
```

### 3.2 Tạo hội thoại P2P không trùng lặp (`ConversationDAO`)
```sql
INSERT IGNORE INTO conversations (type, p2p_pair_key, created_at, updated_at)
VALUES ('P2P', ?, ?, ?);
SELECT conversation_id FROM conversations WHERE p2p_pair_key = ?;
```

### 3.3 Phân trang lịch sử bằng Cursor (`MessageDAO`)
```sql
SELECT m.message_id, m.client_msg_id, m.conversation_id, m.sender_id,
       m.msg_type, m.content, m.server_time_ms, m.is_deleted,
       u.username, u.display_name, u.avatar_url,
       a.attachment_id, a.original_name, a.mime_type, a.file_size_bytes,
       a.sha256_checksum, a.thumbnail_path, a.duration_ms, a.width, a.height
FROM messages m
LEFT JOIN users u ON m.sender_id = u.user_id
LEFT JOIN message_attachments a ON m.message_id = a.message_id
WHERE m.conversation_id = ?
  AND (? IS NULL OR m.message_id < ?)
ORDER BY m.message_id DESC
LIMIT ?;
```
*(Ghi chú: Dùng `LEFT JOIN users` để không crash nếu tài khoản người gửi bị xóa; đảo ngược list trước khi gửi về Client).*

### 3.4 Cập nhật trạng thái tin nhắn một chiều — Chống lùi trạng thái (`ReceiptDAO`)
```sql
-- Chuyển sang DELIVERED (chỉ khi đang là SENT)
UPDATE message_receipts
SET state = 'DELIVERED', updated_at = ?
WHERE message_id = ? AND user_id = ? AND state = 'SENT';

-- Chuyển sang READ (chỉ khi đang là SENT hoặc DELIVERED)
UPDATE message_receipts
SET state = 'READ', updated_at = ?
WHERE message_id <= ? AND user_id = ? AND state IN ('SENT', 'DELIVERED');

-- Cập nhật con trỏ đã đọc trong conversation_members
UPDATE conversation_members
SET last_read_msg_id = GREATEST(last_read_msg_id, ?)
WHERE conversation_id = ? AND user_id = ?;
```

## 4. Cấu trúc Cache & Lưu trữ ngoài DB
- **Server Disk Storage:**
  - `/storage/tmp/{attachmentId}.part` (file đang upload; xóa ngay nếu lỗi hoặc quá 1 giờ)
  - `/storage/files/{yyyy}/{MM}/{attachmentId}` (file đã verify SHA-256)
  - `/storage/thumbs/{attachmentId}.jpg` (thumbnail ảnh/video 320px)
  - `/storage/videos/{yyyy}/{MM}/{attachmentId}.mp4`
- **Client Local Cache:**
  - `~/.zalochat/cache/thumbs/{attachmentId}.jpg` (LRU max 200 MB)
  - `~/.zalochat/cache/videos/{attachmentId}.mp4`
  - `~/.zalochat/cache/audio/{attachmentId}.wav`