package com.zalochat.server.dao;

import com.zalochat.server.config.DbPool;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Bảng friendships: mỗi cặp user là đúng 1 dòng (user_low_id &lt; user_high_id), nên mời chéo không tạo dòng trùng. */
public final class FriendDAO {

  public record Row(long requesterId, String status, long createdAt) {}

  public record Person(long userId, String username, String email, String displayName, String avatarUrl, String status, Long lastSeenAt) {}

  public record Pending(Person person, long requesterId, long createdAt) {}

  private static final String DDL =
      "CREATE TABLE IF NOT EXISTS friendships ("
          + "user_low_id BIGINT NOT NULL, user_high_id BIGINT NOT NULL, requester_id BIGINT NOT NULL, "
          + "status ENUM('PENDING','ACCEPTED') NOT NULL DEFAULT 'PENDING', created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, "
          + "PRIMARY KEY (user_low_id, user_high_id), CONSTRAINT chk_friend_order CHECK (user_low_id < user_high_id), "
          + "FOREIGN KEY (user_low_id) REFERENCES users(user_id) ON DELETE CASCADE, "
          + "FOREIGN KEY (user_high_id) REFERENCES users(user_id) ON DELETE CASCADE, "
          + "FOREIGN KEY (requester_id) REFERENCES users(user_id) ON DELETE CASCADE, "
          + "INDEX idx_friend_high (user_high_id, status)) ENGINE=InnoDB";

  /** Idempotent: tạo bảng nếu thiếu, không đụng dữ liệu cũ. Gọi khi Server khởi động (giống ensureReactionCollation). */
  public static void ensureFriendshipSchema(DbPool pool) throws SQLException {
    pool.read(
        c -> {
          try (Statement st = c.createStatement()) {
            st.executeUpdate(DDL);
          }
          return null;
        });
  }

  /** NONE | PENDING_SENT | PENDING_RECEIVED | ACCEPTED — theo góc nhìn của {@code me}. */
  public static String relation(String status, long requesterId, long me) {
    if (status == null) return "NONE";
    if ("ACCEPTED".equals(status)) return "ACCEPTED";
    return requesterId == me ? "PENDING_SENT" : "PENDING_RECEIVED";
  }

  /** @return true nếu vừa tạo lời mời mới; false nếu cặp này đã có dòng (INSERT IGNORE, an toàn khi hai người mời cùng lúc). */
  public boolean insertPending(Connection c, long requester, long other, long now) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT IGNORE INTO friendships (user_low_id, user_high_id, requester_id, status, created_at, updated_at) VALUES (?, ?, ?, 'PENDING', ?, ?)")) {
      ps.setLong(1, Math.min(requester, other));
      ps.setLong(2, Math.max(requester, other));
      ps.setLong(3, requester);
      ps.setLong(4, now);
      ps.setLong(5, now);
      return ps.executeUpdate() == 1;
    }
  }

  public Optional<Row> lock(Connection c, long a, long b) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT requester_id, status, created_at FROM friendships WHERE user_low_id = ? AND user_high_id = ? FOR UPDATE")) {
      ps.setLong(1, Math.min(a, b));
      ps.setLong(2, Math.max(a, b));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(new Row(rs.getLong(1), rs.getString(2), rs.getLong(3))) : Optional.empty();
      }
    }
  }

  public void accept(Connection c, long a, long b, long now) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE friendships SET status = 'ACCEPTED', updated_at = ? WHERE user_low_id = ? AND user_high_id = ? AND status = 'PENDING'")) {
      ps.setLong(1, now);
      ps.setLong(2, Math.min(a, b));
      ps.setLong(3, Math.max(a, b));
      ps.executeUpdate();
    }
  }

  public void delete(Connection c, long a, long b) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM friendships WHERE user_low_id = ? AND user_high_id = ?")) {
      ps.setLong(1, Math.min(a, b));
      ps.setLong(2, Math.max(a, b));
      ps.executeUpdate();
    }
  }

  private static final String OTHER_JOIN =
      "FROM friendships f JOIN users u ON u.user_id = IF(f.user_low_id = ?, f.user_high_id, f.user_low_id) "
          + "WHERE (f.user_low_id = ? OR f.user_high_id = ?) AND u.is_verified = 1 AND f.status = ? ";
  private static final String PERSON_COLS = "u.user_id, u.username, u.email, u.display_name, u.avatar_url, u.status, u.last_seen_at";

  public List<Person> friends(Connection c, long me) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT " + PERSON_COLS + " " + OTHER_JOIN + "ORDER BY u.display_name, u.user_id")) {
      bind(ps, me, "ACCEPTED");
      try (ResultSet rs = ps.executeQuery()) {
        List<Person> out = new ArrayList<>();
        while (rs.next()) out.add(person(rs));
        return out;
      }
    }
  }

  public List<Pending> pending(Connection c, long me) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT " + PERSON_COLS + ", f.requester_id, f.created_at " + OTHER_JOIN + "ORDER BY f.created_at DESC")) {
      bind(ps, me, "PENDING");
      try (ResultSet rs = ps.executeQuery()) {
        List<Pending> out = new ArrayList<>();
        while (rs.next()) out.add(new Pending(person(rs), rs.getLong(8), rs.getLong(9)));
        return out;
      }
    }
  }

  public Set<Long> friendIds(Connection c, long me) throws SQLException {
    Set<Long> ids = new LinkedHashSet<>();
    for (Person p : friends(c, me)) ids.add(p.userId());
    return ids;
  }

  private static void bind(PreparedStatement ps, long me, String status) throws SQLException {
    ps.setLong(1, me);
    ps.setLong(2, me);
    ps.setLong(3, me);
    ps.setString(4, status);
  }

  private static Person person(ResultSet rs) throws SQLException {
    long seen = rs.getLong(7);
    return new Person(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.wasNull() ? null : seen);
  }
}
