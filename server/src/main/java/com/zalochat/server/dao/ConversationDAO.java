package com.zalochat.server.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** conversations + conversation_members. Mọi hàm nhận Connection để service tự quyết autocommit/transaction. */
public final class ConversationDAO {

  /** Một dòng danh sách hội thoại của user (chưa gồm tin cuối và thành viên). */
  public record ListRow(long conversationId, String type, String name, long updatedAt, long unread, Long lastMessageId) {}

  public record MemberRow(long conversationId, long userId, String username, String displayName, String avatarUrl, String role, Long lastSeenAt) {}

  /**
   * Tạo hội thoại P2P không trùng (DATA-SCHEMA §3.2): INSERT IGNORE rồi SELECT theo p2p_pair_key (UNIQUE), sau đó đảm bảo 2 dòng thành viên.
   * Gọi trên Connection autocommit để mỗi câu lệnh thấy dữ liệu mới nhất của luồng đồng thời kia (không dính snapshot cũ).
   */
  public long findOrCreateP2p(Connection c, long userA, long userB, long now) throws SQLException {
    String key = Math.min(userA, userB) + ":" + Math.max(userA, userB);
    try (PreparedStatement ps =
        c.prepareStatement("INSERT IGNORE INTO conversations (type, p2p_pair_key, created_at, updated_at) VALUES ('P2P', ?, ?, ?)")) {
      ps.setString(1, key);
      ps.setLong(2, now);
      ps.setLong(3, now);
      ps.executeUpdate();
    }
    long id;
    try (PreparedStatement ps = c.prepareStatement("SELECT conversation_id FROM conversations WHERE p2p_pair_key = ?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) throw new SQLException("P2P conversation not found after INSERT IGNORE");
        id = rs.getLong(1);
      }
    }
    try (PreparedStatement ps =
        c.prepareStatement("INSERT IGNORE INTO conversation_members (conversation_id, user_id, role, joined_at) VALUES (?, ?, 'MEMBER', ?)")) {
      for (long uid : new long[] {userA, userB}) {
        ps.setLong(1, id);
        ps.setLong(2, uid);
        ps.setLong(3, now);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    return id;
  }

  public long insertGroup(Connection c, String name, long ownerId, long now) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO conversations (type, name, owner_id, created_at, updated_at) VALUES ('GROUP', ?, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setLong(2, ownerId);
      ps.setLong(3, now);
      ps.setLong(4, now);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        if (!rs.next()) throw new SQLException("No generated key for conversations");
        return rs.getLong(1);
      }
    }
  }

  /** Khóa dòng nhóm (FOR UPDATE) để các thao tác quản lý thành viên tuần tự. @return false nếu không tồn tại / không phải GROUP. */
  public boolean lockGroup(Connection c, long convId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM conversations WHERE conversation_id = ? AND type = 'GROUP' FOR UPDATE")) {
      ps.setLong(1, convId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /** @throws java.sql.SQLIntegrityConstraintViolationException nếu đã là thành viên. */
  public void addMember(Connection c, long convId, long userId, String role, long now) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("INSERT INTO conversation_members (conversation_id, user_id, role, joined_at) VALUES (?, ?, ?, ?)")) {
      ps.setLong(1, convId);
      ps.setLong(2, userId);
      ps.setString(3, role);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  public Optional<String> roleOf(Connection c, long convId, long userId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT role FROM conversation_members WHERE conversation_id = ? AND user_id = ?")) {
      ps.setLong(1, convId);
      ps.setLong(2, userId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
      }
    }
  }

  public void removeMember(Connection c, long convId, long userId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM conversation_members WHERE conversation_id = ? AND user_id = ?")) {
      ps.setLong(1, convId);
      ps.setLong(2, userId);
      ps.executeUpdate();
    }
  }

  /** Thành viên vào sớm nhất; cùng mili-giây (vd. lúc tạo nhóm) thì lấy user_id nhỏ hơn cho tất định. */
  public Optional<Long> oldestMember(Connection c, long convId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT user_id FROM conversation_members WHERE conversation_id = ? ORDER BY joined_at ASC, user_id ASC LIMIT 1")) {
      ps.setLong(1, convId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty();
      }
    }
  }

  public void transferOwnership(Connection c, long convId, long newOwnerId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("UPDATE conversation_members SET role = 'OWNER' WHERE conversation_id = ? AND user_id = ?")) {
      ps.setLong(1, convId);
      ps.setLong(2, newOwnerId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = c.prepareStatement("UPDATE conversations SET owner_id = ? WHERE conversation_id = ?")) {
      ps.setLong(1, newOwnerId);
      ps.setLong(2, convId);
      ps.executeUpdate();
    }
  }

  /** Xóa nhóm (CASCADE xóa thành viên, tin nhắn, reaction, receipt). */
  public void delete(Connection c, long convId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM conversations WHERE conversation_id = ?")) {
      ps.setLong(1, convId);
      ps.executeUpdate();
    }
  }

  /** Cập nhật updated_at. Gọi TRƯỚC khi chèn tin để giữ khóa dòng hội thoại (tránh deadlock nâng khóa S→X do FK của messages). */
  public void touch(Connection c, long convId, long now) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("UPDATE conversations SET updated_at = ? WHERE conversation_id = ?")) {
      ps.setLong(1, now);
      ps.setLong(2, convId);
      ps.executeUpdate();
    }
  }

  public Set<Long> memberIds(Connection c, long convId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT user_id FROM conversation_members WHERE conversation_id = ?")) {
      ps.setLong(1, convId);
      try (ResultSet rs = ps.executeQuery()) {
        Set<Long> ids = new LinkedHashSet<>();
        while (rs.next()) ids.add(rs.getLong(1));
        return ids;
      }
    }
  }

  /** Mọi user chung ít nhất 1 hội thoại với userId (đối tượng nhận USER_PROFILE_UPDATED). */
  public Set<Long> coMemberIds(Connection c, long userId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT DISTINCT b.user_id FROM conversation_members a "
                + "JOIN conversation_members b ON a.conversation_id = b.conversation_id WHERE a.user_id = ?")) {
      ps.setLong(1, userId);
      try (ResultSet rs = ps.executeQuery()) {
        Set<Long> ids = new LinkedHashSet<>();
        while (rs.next()) ids.add(rs.getLong(1));
        return ids;
      }
    }
  }

  /** Hội thoại của user, mới nhất trước; P2P chưa có tin nào bị ẩn. unread = tin của người khác có id > last_read_msg_id. */
  public List<ListRow> listForUser(Connection c, long userId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT c.conversation_id, c.type, c.name, c.updated_at, "
                + "(SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.conversation_id "
                + "   AND m.message_id > cm.last_read_msg_id AND m.sender_id <> cm.user_id AND m.is_deleted = 0) AS unread, "
                + "(SELECT MAX(m2.message_id) FROM messages m2 WHERE m2.conversation_id = c.conversation_id) AS last_msg_id "
                + "FROM conversation_members cm JOIN conversations c ON c.conversation_id = cm.conversation_id "
                + "WHERE cm.user_id = ? AND (c.type = 'GROUP' OR EXISTS "
                + "  (SELECT 1 FROM messages m3 WHERE m3.conversation_id = c.conversation_id)) "
                + "ORDER BY c.updated_at DESC, c.conversation_id DESC")) {
      ps.setLong(1, userId);
      try (ResultSet rs = ps.executeQuery()) {
        List<ListRow> out = new ArrayList<>();
        while (rs.next()) {
          long last = rs.getLong("last_msg_id");
          Long lastId = rs.wasNull() ? null : last;
          out.add(new ListRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong("unread"), lastId));
        }
        return out;
      }
    }
  }

  /** Thành viên (kèm hồ sơ) của nhiều hội thoại trong 1 truy vấn. */
  public Map<Long, List<MemberRow>> membersOf(Connection c, Collection<Long> convIds) throws SQLException {
    Map<Long, List<MemberRow>> out = new HashMap<>();
    if (convIds.isEmpty()) return out;
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT cm.conversation_id, cm.user_id, u.username, u.display_name, u.avatar_url, cm.role, u.last_seen_at "
                + "FROM conversation_members cm JOIN users u ON u.user_id = cm.user_id "
                + "WHERE cm.conversation_id IN (" + Sql.in(convIds.size()) + ") ORDER BY cm.joined_at, cm.user_id")) {
      int i = 1;
      for (long id : convIds) ps.setLong(i++, id);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long conv = rs.getLong(1);
          long seen = rs.getLong(7);
          Long lastSeen = rs.wasNull() ? null : seen;
          out.computeIfAbsent(conv, k -> new ArrayList<>())
              .add(new MemberRow(conv, rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), lastSeen));
        }
      }
    }
    return out;
  }

  /** Con trỏ đã đọc: chỉ tiến, không lùi. Chỉ được gọi từ MSG_READ_RECEIPT. */
  public void advanceReadCursor(Connection c, long convId, long userId, long messageId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE conversation_members SET last_read_msg_id = GREATEST(last_read_msg_id, ?) WHERE conversation_id = ? AND user_id = ?")) {
      ps.setLong(1, messageId);
      ps.setLong(2, convId);
      ps.setLong(3, userId);
      ps.executeUpdate();
    }
  }
}
