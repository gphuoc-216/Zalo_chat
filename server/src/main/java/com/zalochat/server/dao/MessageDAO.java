package com.zalochat.server.dao;

import com.zalochat.server.config.DbPool;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** messages, message_reactions và tìm kiếm. Mọi câu SQL dùng PreparedStatement; Connection do service quản lý. */
public final class MessageDAO {

  public record Existing(long messageId, long conversationId, long serverTimeMs) {}

  public record AttachmentRow(
      String attachmentId, String originalName, String mimeType, long fileSizeBytes, String sha256,
      boolean hasThumbnail, Integer durationMs, Integer width, Integer height) {}

  /** username/displayName/avatarUrl = null khi tài khoản người gửi không còn (LEFT JOIN). */
  public record Row(
      long messageId, long conversationId, long senderId, String msgType, String content, long serverTimeMs,
      String username, String displayName, String avatarUrl, AttachmentRow attachment) {}

  /** Hội thoại + người gửi của 1 tin. */
  public record Header(long conversationId, long senderId) {}

  public record SearchHit(long messageId, long conversationId, String content, long serverTimeMs) {}

  private static final String SELECT_ROWS =
      "SELECT m.message_id, m.conversation_id, m.sender_id, m.msg_type, m.content, m.server_time_ms, "
          + "u.username, u.display_name, u.avatar_url, "
          + "a.attachment_id, a.original_name, a.mime_type, a.file_size_bytes, a.sha256_checksum, a.thumbnail_path, "
          + "a.duration_ms, a.width, a.height "
          + "FROM messages m LEFT JOIN users u ON m.sender_id = u.user_id "
          + "LEFT JOIN message_attachments a ON m.message_id = a.message_id ";

  // ------------------------------------------------------------- messages

  public Optional<Existing> findExisting(Connection c, long senderId, String clientMsgId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT message_id, conversation_id, server_time_ms FROM messages WHERE sender_id = ? AND client_msg_id = ?")) {
      ps.setLong(1, senderId);
      ps.setString(2, clientMsgId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(new Existing(rs.getLong(1), rs.getLong(2), rs.getLong(3))) : Optional.empty();
      }
    }
  }

  /** @throws java.sql.SQLIntegrityConstraintViolationException (errorCode 1062) khi trùng UNIQUE(sender_id, client_msg_id). */
  public long insert(Connection c, String clientMsgId, long convId, long senderId, String msgType, String content, long serverTimeMs)
      throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO messages (client_msg_id, conversation_id, sender_id, msg_type, content, server_time_ms) VALUES (?, ?, ?, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, clientMsgId);
      ps.setLong(2, convId);
      ps.setLong(3, senderId);
      ps.setString(4, msgType);
      ps.setString(5, content);
      ps.setLong(6, serverTimeMs);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        if (!rs.next()) throw new SQLException("No generated key for messages");
        return rs.getLong(1);
      }
    }
  }

  /** Cursor Pagination (DATA-SCHEMA §3.3): mới → cũ; service đảo lại trước khi trả về. before = null → trang mới nhất. */
  public List<Row> history(Connection c, long convId, Long before, int limit) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(SELECT_ROWS + "WHERE m.conversation_id = ? AND (? IS NULL OR m.message_id < ?) ORDER BY m.message_id DESC LIMIT ?")) {
      ps.setLong(1, convId);
      if (before == null) {
        ps.setNull(2, Types.BIGINT);
        ps.setNull(3, Types.BIGINT);
      } else {
        ps.setLong(2, before);
        ps.setLong(3, before);
      }
      ps.setInt(4, limit);
      return rows(ps);
    }
  }

  public List<Row> findByIds(Connection c, Collection<Long> ids) throws SQLException {
    if (ids.isEmpty()) return List.of();
    try (PreparedStatement ps = c.prepareStatement(SELECT_ROWS + "WHERE m.message_id IN (" + Sql.in(ids.size()) + ")")) {
      int i = 1;
      for (long id : ids) ps.setLong(i++, id);
      return rows(ps);
    }
  }

  private static List<Row> rows(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      List<Row> out = new ArrayList<>();
      while (rs.next()) {
        AttachmentRow att = null;
        String attId = rs.getString("attachment_id");
        if (attId != null) {
          att = new AttachmentRow(
              attId, rs.getString("original_name"), rs.getString("mime_type"), rs.getLong("file_size_bytes"),
              rs.getString("sha256_checksum"), rs.getString("thumbnail_path") != null,
              (Integer) rs.getObject("duration_ms"), (Integer) rs.getObject("width"), (Integer) rs.getObject("height"));
        }
        out.add(new Row(
            rs.getLong("message_id"), rs.getLong("conversation_id"), rs.getLong("sender_id"), rs.getString("msg_type"),
            rs.getString("content"), rs.getLong("server_time_ms"),
            rs.getString("username"), rs.getString("display_name"), rs.getString("avatar_url"), att));
      }
      return out;
    }
  }

  // ------------------------------------------------------------- search

  /** MATCH ... AGAINST trong các hội thoại user tham gia (convId = null: tất cả). */
  public List<SearchHit> searchFulltext(Connection c, long userId, Long convId, String keyword, int limit) throws SQLException {
    return search(c, userId, convId, "MATCH(m.content) AGAINST (? IN NATURAL LANGUAGE MODE)", keyword, limit);
  }

  /** Dự phòng khi FULLTEXT không có kết quả (từ < innodb_ft_min_token_size, tìm theo phần của từ...). */
  public List<SearchHit> searchLike(Connection c, long userId, Long convId, String keyword, int limit) throws SQLException {
    String like = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    return search(c, userId, convId, "m.content LIKE ?", like, limit);
  }

  private List<SearchHit> search(Connection c, long userId, Long convId, String predicate, String param, int limit) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT m.message_id, m.conversation_id, m.content, m.server_time_ms FROM messages m "
                + "JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = ? "
                + "WHERE m.is_deleted = 0 AND m.msg_type <> 'SYSTEM' AND (? IS NULL OR m.conversation_id = ?) AND " + predicate
                + " ORDER BY m.message_id DESC LIMIT ?")) {
      ps.setLong(1, userId);
      if (convId == null) {
        ps.setNull(2, Types.BIGINT);
        ps.setNull(3, Types.BIGINT);
      } else {
        ps.setLong(2, convId);
        ps.setLong(3, convId);
      }
      ps.setString(4, param);
      ps.setInt(5, limit);
      try (ResultSet rs = ps.executeQuery()) {
        List<SearchHit> out = new ArrayList<>();
        while (rs.next()) out.add(new SearchHit(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4)));
        return out;
      }
    }
  }

  // ------------------------------------------------------------ reactions

  public Optional<Long> conversationOf(Connection c, long messageId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT conversation_id FROM messages WHERE message_id = ?")) {
      ps.setLong(1, messageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty();
      }
    }
  }

  public Optional<Header> header(Connection c, long messageId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT conversation_id, sender_id FROM messages WHERE message_id = ?")) {
      ps.setLong(1, messageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(new Header(rs.getLong(1), rs.getLong(2))) : Optional.empty();
      }
    }
  }

  /** @return true nếu có reaction và đã gỡ (toggle → REMOVE). */
  public boolean removeReaction(Connection c, long messageId, long userId, String emoji) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM message_reactions WHERE message_id = ? AND user_id = ? AND emoji_code = ?")) {
      ps.setLong(1, messageId);
      ps.setLong(2, userId);
      ps.setString(3, emoji);
      return ps.executeUpdate() > 0;
    }
  }

  public void addReaction(Connection c, long messageId, long userId, String emoji, long now) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("INSERT IGNORE INTO message_reactions (message_id, user_id, emoji_code, created_at) VALUES (?, ?, ?, ?)")) {
      ps.setLong(1, messageId);
      ps.setLong(2, userId);
      ps.setString(3, emoji);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  /** Tổng hợp {emoji → số người} cho nhiều tin trong 1 truy vấn (GROUP BY COUNT). */
  public Map<Long, Map<String, Integer>> summaries(Connection c, Collection<Long> messageIds) throws SQLException {
    Map<Long, Map<String, Integer>> out = new HashMap<>();
    if (messageIds.isEmpty()) return out;
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT message_id, emoji_code, COUNT(*) AS cnt FROM message_reactions WHERE message_id IN (" + Sql.in(messageIds.size())
                + ") GROUP BY message_id, emoji_code ORDER BY message_id, MIN(created_at)")) {
      int i = 1;
      for (long id : messageIds) ps.setLong(i++, id);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.computeIfAbsent(rs.getLong(1), k -> new LinkedHashMap<>()).put(rs.getString(2), rs.getInt(3));
      }
    }
    return out;
  }

  public Map<String, Integer> summary(Connection c, long messageId) throws SQLException {
    return summaries(c, List.of(messageId)).getOrDefault(messageId, Map.of());
  }

  /** Các emoji mà userId đã thả trên từng tin (để client tô sáng). */
  public Map<Long, List<String>> reactionsOf(Connection c, long userId, Collection<Long> messageIds) throws SQLException {
    Map<Long, List<String>> out = new HashMap<>();
    if (messageIds.isEmpty()) return out;
    try (PreparedStatement ps =
        c.prepareStatement("SELECT message_id, emoji_code FROM message_reactions WHERE user_id = ? AND message_id IN (" + Sql.in(messageIds.size()) + ")")) {
      ps.setLong(1, userId);
      int i = 2;
      for (long id : messageIds) ps.setLong(i++, id);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2));
      }
    }
    return out;
  }

  /**
   * Schema gốc dùng utf8mb4_unicode_ci cho emoji_code: collation này coi mọi ký tự ngoài BMP là BẰNG NHAU (😂 = 😢 = 👍...),
   * làm khóa chính (message_id, user_id, emoji_code) va chạm và GROUP BY gộp sai. Đổi cột sang utf8mb4_bin (so sánh theo byte).
   */
  public static void ensureReactionCollation(DbPool pool) throws SQLException {
    pool.read(
        c -> {
          String current;
          try (PreparedStatement ps =
              c.prepareStatement(
                  "SELECT COLLATION_NAME FROM information_schema.COLUMNS "
                      + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'message_reactions' AND COLUMN_NAME = 'emoji_code'");
              ResultSet rs = ps.executeQuery()) {
            current = rs.next() ? rs.getString(1) : null;
          }
          if (current != null && !"utf8mb4_bin".equals(current)) {
            try (Statement st = c.createStatement()) {
              st.executeUpdate("ALTER TABLE message_reactions MODIFY emoji_code VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL");
            }
          }
          return null;
        });
  }
}
