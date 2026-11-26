-- ZaloChat — MySQL 8.0 schema (nguồn: docs/DATA-SCHEMA.md §2). Chạy: mysql -u root -p < database/schema.sql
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
  emoji_code      VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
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

-- 9. Kết bạn (cặp chuẩn hóa user_low_id < user_high_id nên mỗi cặp chỉ có đúng 1 dòng, bất kể ai mời trước)
CREATE TABLE IF NOT EXISTS friendships (
  user_low_id   BIGINT NOT NULL,
  user_high_id  BIGINT NOT NULL,
  requester_id  BIGINT NOT NULL,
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
