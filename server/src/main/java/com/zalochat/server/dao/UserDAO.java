package com.zalochat.server.dao;

import com.zalochat.server.config.DbPool;
import com.zalochat.shared.model.User;
import com.zalochat.shared.model.UserProfileDTO;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class UserDAO {

  private static final String COLS =
      "user_id, username, email, password_hash, display_name, avatar_url, status, last_seen_at, is_verified, created_at";

  private final DbPool pool;

  public UserDAO(DbPool pool) {
    this.pool = pool;
  }

  /** Dọn trạng thái sau crash (ARCHITECTURE §5 bước 3). */
  public void resetAllOffline() throws SQLException {
    try (Connection c = pool.getConnection();
        PreparedStatement ps = c.prepareStatement("UPDATE users SET status = 'OFFLINE'")) {
      ps.executeUpdate();
    }
  }

  public Optional<User> findByUsername(String username) throws SQLException {
    try (Connection c = pool.getConnection()) {
      return findByUsername(c, username);
    }
  }

  public Optional<User> findByUsername(Connection c, String username) throws SQLException {
    return queryOne(c, "SELECT " + COLS + " FROM users WHERE username = ?", username);
  }

  public Optional<User> findByEmail(Connection c, String email) throws SQLException {
    return queryOne(c, "SELECT " + COLS + " FROM users WHERE email = ?", email);
  }

  /** @throws java.sql.SQLIntegrityConstraintViolationException trùng username/email (SQLState 23000). */
  public long insertUnverified(Connection c, String username, String email, String passwordHash, String displayName, long now)
      throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO users (username, email, password_hash, display_name, status, is_verified, created_at) "
                + "VALUES (?, ?, ?, ?, 'OFFLINE', 0, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, username);
      ps.setString(2, email);
      ps.setString(3, passwordHash);
      ps.setString(4, displayName);
      ps.setLong(5, now);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        if (!rs.next()) throw new SQLException("No generated key for users");
        return rs.getLong(1);
      }
    }
  }

  /** Đăng ký lại khi tài khoản chưa xác thực: ghi đè mật khẩu + tên hiển thị. */
  public void updateUnverified(Connection c, long userId, String passwordHash, String displayName) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE users SET password_hash = ?, display_name = ? WHERE user_id = ? AND is_verified = 0")) {
      ps.setString(1, passwordHash);
      ps.setString(2, displayName);
      ps.setLong(3, userId);
      ps.executeUpdate();
    }
  }

  /** @return số dòng cập nhật (0 nếu user không còn). */
  public int markVerified(Connection c, String email) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("UPDATE users SET is_verified = 1 WHERE email = ?")) {
      ps.setString(1, email);
      return ps.executeUpdate();
    }
  }

  public void deleteUnverified(long userId) throws SQLException {
    try (Connection c = pool.getConnection();
        PreparedStatement ps = c.prepareStatement("DELETE FROM users WHERE user_id = ? AND is_verified = 0")) {
      ps.setLong(1, userId);
      ps.executeUpdate();
    }
  }

  public void setOnline(long userId) throws SQLException {
    try (Connection c = pool.getConnection();
        PreparedStatement ps = c.prepareStatement("UPDATE users SET status = 'ONLINE' WHERE user_id = ?")) {
      ps.setLong(1, userId);
      ps.executeUpdate();
    }
  }

  public void setOffline(long userId, long lastSeenMs) throws SQLException {
    try (Connection c = pool.getConnection();
        PreparedStatement ps =
            c.prepareStatement("UPDATE users SET status = 'OFFLINE', last_seen_at = ? WHERE user_id = ?")) {
      ps.setLong(1, lastSeenMs);
      ps.setLong(2, userId);
      ps.executeUpdate();
    }
  }

  /** Hồ sơ công khai của user đã xác thực (F12). */
  public Optional<UserProfileDTO> findProfile(Connection c, long userId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT user_id, username, display_name, avatar_url FROM users WHERE user_id = ? AND is_verified = 1")) {
      ps.setLong(1, userId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? Optional.of(new UserProfileDTO(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)))
            : Optional.empty();
      }
    }
  }

  /** Tìm user đã xác thực theo username/display_name (không phân biệt hoa thường/dấu nhờ utf8mb4_unicode_ci), loại trừ chính mình. */
  public List<User> search(Connection c, long selfId, String keyword, int limit) throws SQLException {
    String like = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT " + COLS + " FROM users WHERE is_verified = 1 AND user_id <> ? "
                + "AND (username LIKE ? OR display_name LIKE ?) ORDER BY display_name, user_id LIMIT ?")) {
      ps.setLong(1, selfId);
      ps.setString(2, like);
      ps.setString(3, like);
      ps.setInt(4, limit);
      try (ResultSet rs = ps.executeQuery()) {
        List<User> out = new ArrayList<>();
        while (rs.next()) out.add(map(rs));
        return out;
      }
    }
  }

  public record FriendHit(long userId, String username, String displayName, String avatarUrl, String status, Long lastSeenAt, String relation) {}

  /**
   * Tìm để kết bạn: Gmail phải khớp CHÍNH XÁC (chống dò danh sách email), username/display_name khớp một phần. Chỉ user đã xác thực,
   * loại trừ chính mình, kèm quan hệ hiện tại (NONE / PENDING_SENT / PENDING_RECEIVED / ACCEPTED).
   */
  public List<FriendHit> searchForFriends(Connection c, long selfId, String keyword, int limit) throws SQLException {
    String like = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT u.user_id, u.username, u.display_name, u.avatar_url, u.status, u.last_seen_at, f.status, f.requester_id "
                + "FROM users u LEFT JOIN friendships f ON f.user_low_id = LEAST(u.user_id, ?) AND f.user_high_id = GREATEST(u.user_id, ?) "
                + "WHERE u.is_verified = 1 AND u.user_id <> ? AND (u.email = ? OR u.username LIKE ? OR u.display_name LIKE ?) "
                + "ORDER BY (u.email = ?) DESC, u.display_name, u.user_id LIMIT ?")) {
      ps.setLong(1, selfId);
      ps.setLong(2, selfId);
      ps.setLong(3, selfId);
      ps.setString(4, keyword);
      ps.setString(5, like);
      ps.setString(6, like);
      ps.setString(7, keyword);
      ps.setInt(8, limit);
      try (ResultSet rs = ps.executeQuery()) {
        List<FriendHit> out = new ArrayList<>();
        while (rs.next()) {
          long seen = rs.getLong(6);
          Long lastSeen = rs.wasNull() ? null : seen;
          String fs = rs.getString(7);
          out.add(new FriendHit(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), lastSeen, FriendDAO.relation(fs, rs.getLong(8), selfId)));
        }
        return out;
      }
    }
  }

  public void updateDisplayName(Connection c, long userId, String displayName) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("UPDATE users SET display_name = ? WHERE user_id = ?")) {
      ps.setString(1, displayName);
      ps.setLong(2, userId);
      ps.executeUpdate();
    }
  }

  private static Optional<User> queryOne(Connection c, String sql, String param) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(map(rs)) : Optional.empty();
      }
    }
  }

  private static User map(ResultSet rs) throws SQLException {
    long lastSeen = rs.getLong("last_seen_at");
    Long lastSeenAt = rs.wasNull() ? null : lastSeen;
    return new User(
        rs.getLong("user_id"),
        rs.getString("username"),
        rs.getString("email"),
        rs.getString("password_hash"),
        rs.getString("display_name"),
        rs.getString("avatar_url"),
        User.Status.valueOf(rs.getString("status")),
        lastSeenAt,
        rs.getBoolean("is_verified"),
        rs.getLong("created_at"));
  }
}
