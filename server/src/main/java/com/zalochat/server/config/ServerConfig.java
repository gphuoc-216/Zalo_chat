package com.zalochat.server.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Cấu hình server. Ưu tiên: biến môi trường &gt; file properties &gt; mặc định.
 * File properties: đường dẫn trong env ZALOCHAT_CONFIG, mặc định server/server.properties (đã .gitignore).
 * Mật khẩu KHÔNG có mặc định — thiếu thì ném IllegalStateException.
 */
public final class ServerConfig {

  private static final String DEFAULT_DB_URL =
      "jdbc:mysql://localhost:3306/zalochat?useUnicode=true&characterEncoding=UTF-8"
          + "&connectionCollation=utf8mb4_unicode_ci&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true";

  private final Properties props;

  private ServerConfig(Properties props) {
    this.props = props;
  }

  public static ServerConfig load() {
    Properties p = new Properties();
    String envPath = System.getenv("ZALOCHAT_CONFIG");
    Path file = Path.of(envPath != null ? envPath : "server/server.properties");
    if (Files.isRegularFile(file)) {
      try (InputStream in = Files.newInputStream(file)) {
        p.load(in);
      } catch (IOException e) {
        throw new IllegalStateException("Cannot read config file " + file, e);
      }
    }
    return new ServerConfig(p);
  }

  public String dbUrl() {
    return get("DB_URL", DEFAULT_DB_URL);
  }

  public String dbUser() {
    return get("DB_USER", "root");
  }

  public String dbPassword() {
    return require("DB_PASSWORD");
  }

  public Path certPath() {
    return Path.of(get("CHAT_CERT_PATH", "server/certs/server.p12"));
  }

  public char[] certPassword() {
    return require("CHAT_CERT_PASSWORD").toCharArray();
  }

  public int controlPort() {
    return Integer.parseInt(get("CONTROL_PORT", "5000"));
  }

  /** null nếu chưa cấu hình SMTP. */
  public String smtpHost() {
    return get("SMTP_HOST", null);
  }

  public int smtpPort() {
    return Integer.parseInt(get("SMTP_PORT", "587"));
  }

  public String smtpUser() {
    return get("SMTP_USER", null);
  }

  public String smtpPassword() {
    return get("SMTP_PASSWORD", null);
  }

  /** Mặc định = SMTP_USER. */
  public String smtpFrom() {
    return get("SMTP_FROM", smtpUser());
  }

  /** Khóa HMAC ký transferToken (Port 5001). Bắt buộc khi chạy ServerMain. */
  public byte[] transferTokenSecret() {
    return require("TRANSFER_TOKEN_SECRET").getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  /** Cổng kênh nhị phân media (mặc định 5001). */
  public int mediaPort() {
    return Integer.parseInt(get("MEDIA_PORT", "5001"));
  }

  /** Thư mục lưu tệp media (mặc định ./storage, đã .gitignore). */
  public Path storageDir() {
    return Path.of(get("STORAGE_DIR", "./storage"));
  }

  /** DEV ONLY: khi chưa có SMTP_HOST, in OTP ra console thay vì gửi mail. Mặc định tắt. */
  public boolean mailDevLog() {
    return "true".equalsIgnoreCase(get("MAIL_DEV_LOG", "false"));
  }

  private String get(String key, String def) {
    String v = System.getenv(key);
    if (v == null) v = props.getProperty(key);
    return v != null ? v : def;
  }

  private String require(String key) {
    String v = get(key, null);
    if (v == null) {
      throw new IllegalStateException("Missing config '" + key + "' (set environment variable or server/server.properties)");
    }
    return v;
  }
}
