package com.zalochat.server.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** message_receipts. Trạng thái chỉ tiến một chiều SENT → DELIVERED → READ (ADR-004, DATA-SCHEMA §3.4). */
public final class ReceiptDAO {

  private static final String[] STATE_BY_RANK = {null, "SENT", "DELIVERED", "READ"};

  /** Batch insert SENT cho từng người nhận, chạy trong cùng transaction gửi tin. */
  public void insertSent(Connection c, long messageId, Collection<Long> userIds, long now) throws SQLException {
    if (userIds.isEmpty()) return;
    try (PreparedStatement ps =
        c.prepareStatement("INSERT INTO message_receipts (message_id, user_id, state, updated_at) VALUES (?, ?, 'SENT', ?)")) {
      for (long uid : userIds) {
        ps.setLong(1, messageId);
        ps.setLong(2, uid);
        ps.setLong(3, now);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  public record Delivered(long conversationId, long senderId, long upToMessageId) {}

  /**
   * Đăng nhập: mọi receipt 'SENT' của user → 'DELIVERED' (đơn điệu — READ không bị đụng tới). Cắt tại id lớn nhất đã thấy nên tin gửi
   * đến sau lúc truy vấn vẫn là SENT và được báo riêng. @return mỗi cặp (hội thoại, người gửi) kèm id tin lớn nhất vừa đổi trạng thái.
   */
  public List<Delivered> markAllDelivered(Connection c, long userId, long now) throws SQLException {
    List<Delivered> out = new ArrayList<>();
    long cutoff = 0;
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT m.conversation_id, m.sender_id, MAX(m.message_id) FROM message_receipts r JOIN messages m ON m.message_id = r.message_id "
                + "WHERE r.user_id = ? AND r.state = 'SENT' GROUP BY m.conversation_id, m.sender_id")) {
      ps.setLong(1, userId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new Delivered(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
          cutoff = Math.max(cutoff, rs.getLong(3));
        }
      }
    }
    if (out.isEmpty()) return out;
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE message_receipts SET state = 'DELIVERED', updated_at = ? WHERE user_id = ? AND state = 'SENT' AND message_id <= ?")) {
      ps.setLong(1, now);
      ps.setLong(2, userId);
      ps.setLong(3, cutoff);
      ps.executeUpdate();
    }
    return out;
  }

  /** SENT → DELIVERED. @return true nếu có dòng được cập nhật (gói DELIVERED đến muộn sau READ thì trả false, không lùi trạng thái). */
  public boolean markDelivered(Connection c, long messageId, long userId, long now) throws SQLException {
    try (PreparedStatement ps =
        // [ÔN TẬP] Chỉ đổi khi đang SENT -> trạng thái chỉ TIẾN, gói đến trễ không làm lùi
        c.prepareStatement("UPDATE message_receipts SET state = 'DELIVERED', updated_at = ? WHERE message_id = ? AND user_id = ? AND state = 'SENT'")) {
      ps.setLong(1, now);
      ps.setLong(2, messageId);
      ps.setLong(3, userId);
      return ps.executeUpdate() > 0;
    }
  }

  /**
   * (SENT|DELIVERED) → READ cho mọi tin của hội thoại có message_id <= upTo.
   * @return các sender có tin vừa chuyển trạng thái (rỗng nếu không có gì đổi) để báo MSG_STATE_UPDATED.
   */
  public Set<Long> markRead(Connection c, long convId, long userId, long upTo, long now) throws SQLException {
    Set<Long> senders = new LinkedHashSet<>();
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT DISTINCT m.sender_id FROM message_receipts r JOIN messages m ON m.message_id = r.message_id "
                + "WHERE r.user_id = ? AND m.conversation_id = ? AND r.message_id <= ? AND r.state IN ('SENT', 'DELIVERED')")) {
      ps.setLong(1, userId);
      ps.setLong(2, convId);
      ps.setLong(3, upTo);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) senders.add(rs.getLong(1));
      }
    }
    if (senders.isEmpty()) return senders;
    try (PreparedStatement ps =
        c.prepareStatement(
            "UPDATE message_receipts r JOIN messages m ON m.message_id = r.message_id SET r.state = 'READ', r.updated_at = ? "
                + "WHERE r.user_id = ? AND m.conversation_id = ? AND r.message_id <= ? AND r.state IN ('SENT', 'DELIVERED')")) {
      ps.setLong(1, now);
      ps.setLong(2, userId);
      ps.setLong(3, convId);
      ps.setLong(4, upTo);
      ps.executeUpdate();
    }
    return senders;
  }

  /** Trạng thái tổng hợp cho người gửi = trạng thái CAO NHẤT trong số người nhận (≥1 người đã nhận/đã xem). Tin không có receipt: không có khóa. */
  public Map<Long, String> aggregateStates(Connection c, Collection<Long> messageIds) throws SQLException {
    Map<Long, String> out = new HashMap<>();
    if (messageIds.isEmpty()) return out;
    // MAX() trên ENUM so sánh theo chuỗi → ép về số thứ tự (state + 0): SENT=1, DELIVERED=2, READ=3
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT message_id, MAX(state + 0) FROM message_receipts WHERE message_id IN (" + Sql.in(messageIds.size()) + ") GROUP BY message_id")) {
      int i = 1;
      for (long id : messageIds) ps.setLong(i++, id);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.put(rs.getLong(1), STATE_BY_RANK[rs.getInt(2)]);
      }
    }
    return out;
  }
}
