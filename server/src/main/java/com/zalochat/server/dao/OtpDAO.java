package com.zalochat.server.dao;

import com.zalochat.server.config.DbPool;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

public final class OtpDAO {

  public static final String PURPOSE_REGISTER = "REGISTER";

  public record Row(long otpId, String otpHash, long expiresAt, int attempts) {}

  private final DbPool pool;

  public OtpDAO(DbPool pool) {
    this.pool = pool;
  }

  /** Vô hiệu các OTP cũ chưa dùng của email này (mỗi email chỉ có 1 OTP hợp lệ). */
  public void invalidateActive(Connection c, String email, String purpose) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE otp_codes SET is_used = 1 WHERE email = ? AND purpose = ? AND is_used = 0")) {
      ps.setString(1, email);
      ps.setString(2, purpose);
      ps.executeUpdate();
    }
  }

  public long insert(Connection c, String email, String otpHash, String purpose, long expiresAt, long now)
      throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO otp_codes (email, otp_hash, purpose, expires_at, attempts, is_used, created_at) "
                + "VALUES (?, ?, ?, ?, 0, 0, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, email);
      ps.setString(2, otpHash);
      ps.setString(3, purpose);
      ps.setLong(4, expiresAt);
      ps.setLong(5, now);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        if (!rs.next()) throw new SQLException("No generated key for otp_codes");
        return rs.getLong(1);
      }
    }
  }

  /** DATA-SCHEMA §3.1 — khóa dòng OTP mới nhất để chống race khi xác thực. Phải gọi trong transaction. */
  public Optional<Row> lockLatestActive(Connection c, String email, String purpose) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT otp_id, otp_hash, expires_at, attempts FROM otp_codes "
                + "WHERE email = ? AND purpose = ? AND is_used = 0 ORDER BY otp_id DESC LIMIT 1 FOR UPDATE")) {
      ps.setString(1, email);
      ps.setString(2, purpose);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) return Optional.empty();
        return Optional.of(new Row(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4)));
      }
    }
  }

  public void incrementAttempts(Connection c, long otpId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("UPDATE otp_codes SET attempts = attempts + 1 WHERE otp_id = ?")) {
      ps.setLong(1, otpId);
      ps.executeUpdate();
    }
  }

  public void markUsed(Connection c, long otpId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("UPDATE otp_codes SET is_used = 1 WHERE otp_id = ?")) {
      ps.setLong(1, otpId);
      ps.executeUpdate();
    }
  }

  /** Rollback khi gửi mail thất bại. */
  public void delete(long otpId) throws SQLException {
    try (Connection c = pool.getConnection();
        PreparedStatement ps = c.prepareStatement("DELETE FROM otp_codes WHERE otp_id = ?")) {
      ps.setLong(1, otpId);
      ps.executeUpdate();
    }
  }
}
