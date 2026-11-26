package com.zalochat.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.server.config.DbPool;
import com.zalochat.server.config.ServerConfig;
import com.zalochat.server.config.SslContextFactory;
import com.zalochat.server.network.ControlServer;
import com.zalochat.server.service.MailOtpService;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.HashUtil;
import com.zalochat.shared.util.TimeUtil;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Milestone 4 (F10): presence, heartbeat/zombie, typing, receipts SENT → DELIVERED → READ — TLS + MySQL thật. */
class PresenceAndReceiptsIntegrationTest extends ChatTestBase {

  /** Chờ PRESENCE_UPDATE của userId với status mong muốn (bỏ qua các gói khác). */
  static JsonNode awaitPresence(TestClient c, long userId, String status) {
    for (Packet p; (p = c.awaitPush(PacketType.PRESENCE_UPDATE)) != null; ) {
      JsonNode n = p.payload();
      if (n.get("userId").asLong() == userId && status.equals(n.get("status").asText())) return n;
    }
    return fail("không nhận được PRESENCE_UPDATE " + status + " của " + userId);
  }

  static JsonNode awaitState(TestClient c, String state) {
    for (Packet p; (p = c.awaitPush(PacketType.MSG_STATE_UPDATED)) != null; ) {
      if (state.equals(p.payload().get("state").asText())) return p.payload();
    }
    return fail("không nhận được MSG_STATE_UPDATED " + state);
  }

  /** Gói không có phản hồi → PING để chắc chắn server đã xử lý xong gói trước đó (cùng luồng đọc, tuần tự). */
  static void sync(TestClient c) throws Exception {
    expect(PacketType.PONG, c.call(PacketType.PING, Map.of()));
  }

  static JsonNode member(JsonNode conv, long userId) {
    for (JsonNode m : conv.get("members")) if (m.get("userId").asLong() == userId) return m;
    return fail("không thấy thành viên " + userId);
  }

  // ===================================================== 1. Presence

  @Test
  void presence_login_logout_abrupt_exactlyOnce() throws Exception {
    User ua = newUser("An"), ub = newUser("Binh"), uc = newUser("Chi");
    TestClient a = login(ua), b = login(ub), c = login(uc); // Chi không chung hội thoại với ai
    long conv = sendP2p(a, b.userId, "chào").get("conversationId").asLong();
    b.awaitPush(PacketType.P2P_MSG_RECEIVE);

    // danh sách hội thoại của Bình thấy An đang ONLINE
    JsonNode m0 = member(convOf(b, conv), a.userId);
    assertEquals("ONLINE", m0.get("status").asText());

    // 1) LOGOUT_REQUEST → OFFLINE kèm lastSeenAt khớp DB
    long t0 = System.currentTimeMillis();
    a.send(PacketType.LOGOUT_REQUEST, Map.of());
    JsonNode off1 = awaitPresence(b, a.userId, "OFFLINE");
    long t1 = System.currentTimeMillis();
    long seen = off1.get("lastSeenAt").asLong();
    assertTrue(seen >= t0 && seen <= t1, "lastSeenAt do server sinh");
    assertEquals(String.valueOf(seen), str("SELECT last_seen_at FROM users WHERE user_id = ?", a.userId));
    assertEquals("OFFLINE", str("SELECT status FROM users WHERE user_id = ?", a.userId));
    JsonNode m1 = member(convOf(b, conv), a.userId);
    assertEquals("OFFLINE", m1.get("status").asText());
    assertEquals(seen, m1.get("lastSeenAt").asLong());

    // 2) đăng nhập lại → ONLINE
    TestClient a2 = login(ua);
    JsonNode on = awaitPresence(b, a.userId, "ONLINE");
    assertEquals("ONLINE", str("SELECT status FROM users WHERE user_id = ?", a.userId));
    assertTrue(on.get("lastSeenAt").asLong() >= seen);

    // 3) ngắt đột ngột (không logout) → OFFLINE
    a2.close();
    awaitPresence(b, a.userId, "OFFLINE");

    // 4) logout rồi đóng socket gần như đồng thời → vẫn chỉ 1 OFFLINE
    TestClient a3 = login(ua);
    awaitPresence(b, a.userId, "ONLINE");
    a3.send(PacketType.LOGOUT_REQUEST, Map.of());
    a3.close();
    awaitPresence(b, a.userId, "OFFLINE");
    Thread.sleep(600);
    sync(b);
    assertEquals(0, b.pending(PacketType.PRESENCE_UPDATE), "OFFLINE chỉ được phát đúng 1 lần");
    sync(c);
    assertEquals(0, c.pending(PacketType.PRESENCE_UPDATE), "người không chung hội thoại không nhận presence");
  }

  // ===================================================== 2. Zombie scanner

  @Test
  void zombieScanner_kicksSilentClient_keepsPingingClient() throws Exception {
    ControlServer fast = startServer(200, 1_500);
    User uz = newUser("Zombie"), up = newUser("Pinger");
    TestClient z = login(uz, fast), p = login(up, fast);
    long start = System.currentTimeMillis();
    for (int i = 0; i < 9; i++) { // ~3,6 giây, dài hơn timeout 1,5 giây
      Thread.sleep(400);
      sync(p);
    }
    assertNull(z.read(), "client im lặng bị server ngắt kết nối");
    assertTrue(System.currentTimeMillis() - start < 8_000);
    for (int i = 0; i < 50 && !"OFFLINE".equals(str("SELECT status FROM users WHERE user_id = ?", z.userId)); i++) Thread.sleep(100);
    assertEquals("OFFLINE", str("SELECT status FROM users WHERE user_id = ?", z.userId));
    assertEquals("ONLINE", str("SELECT status FROM users WHERE user_id = ?", p.userId));
    sync(p); // vẫn sống
  }

  // ===================================================== 3. Typing

  @Test
  void typing_relayedToMembersOnly() throws Exception {
    User ua = newUser("An"), ub = newUser("Binh"), uc = newUser("Chi"), ud = newUser("Dung");
    TestClient a = login(ua), b = login(ub), c = login(uc), d = login(ud);
    long p2p = sendP2p(a, b.userId, "hi").get("conversationId").asLong();

    a.send(PacketType.TYPING_START, Map.of("conversationId", p2p));
    JsonNode t1 = b.awaitPush(PacketType.TYPING_INDICATOR).payload();
    assertEquals(p2p, t1.get("conversationId").asLong());
    assertEquals(a.userId, t1.get("userId").asLong());
    assertEquals("An", t1.get("displayName").asText());
    assertTrue(t1.get("isTyping").asBoolean());
    a.send(PacketType.TYPING_STOP, Map.of("conversationId", p2p));
    assertFalse(b.awaitPush(PacketType.TYPING_INDICATOR).payload().get("isTyping").asBoolean());
    sync(a);
    assertEquals(0, a.pending(PacketType.TYPING_INDICATOR), "không relay lại cho chính người gõ");

    expectError(ErrorCode.ERR_CHAT_001, c.call(PacketType.TYPING_START, Map.of("conversationId", p2p)));
    expectError(ErrorCode.ERR_CHAT_002, c.call(PacketType.TYPING_START, Map.of()));

    long grp = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST typing", "memberIds", List.of(b.userId, c.userId)))).payload().get("conversationId").asLong();
    b.send(PacketType.TYPING_START, Map.of("conversationId", grp));
    assertEquals(b.userId, a.awaitPush(PacketType.TYPING_INDICATOR).payload().get("userId").asLong());
    assertEquals(b.userId, c.awaitPush(PacketType.TYPING_INDICATOR).payload().get("userId").asLong());
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.TYPING_STOP, Map.of("conversationId", grp)));
    sync(d);
    assertEquals(0, d.pending(PacketType.TYPING_INDICATOR));
  }

  // ===================================================== 4. Receipts

  @Test
  void receipts_p2p_monotonic_sent_delivered_read() throws Exception {
    User ua = newUser("An"), ub = newUser("Binh"), uc = newUser("Chi");
    TestClient a = login(ua), b = login(ub), c = login(uc);
    JsonNode ack = sendP2p(a, b.userId, "tin 1");
    long conv = ack.get("conversationId").asLong();
    long m1 = ack.get("messageId").asLong();
    long m2 = sendP2p(a, b.userId, "tin 2").get("messageId").asLong();
    b.awaitPush(PacketType.P2P_MSG_RECEIVE);
    b.awaitPush(PacketType.P2P_MSG_RECEIVE);
    assertEquals("SENT", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m1, b.userId));
    assertEquals("SENT", history(a, conv, null, null).get("messages").get(1).get("state").asText());
    assertEquals(2, convOf(b, conv).get("unreadCount").asLong());

    // SENT → DELIVERED (chỉ push khi có thay đổi)
    b.send(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", conv, "messageId", m1));
    JsonNode d1 = awaitState(a, "DELIVERED");
    assertEquals(m1, d1.get("upToMessageId").asLong());
    assertEquals(b.userId, d1.get("readerId").asLong());
    assertEquals(conv, d1.get("conversationId").asLong());
    b.send(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", conv, "messageId", m1));
    sync(b);
    sync(a);
    assertEquals(0, a.pending(PacketType.MSG_STATE_UPDATED), "ACK lặp không đẩy lại");
    assertEquals("DELIVERED", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m1, b.userId));
    assertEquals("DELIVERED", history(a, conv, null, null).get("messages").get(0).get("state").asText());

    // HISTORY_FETCH không tự đánh dấu đã đọc nữa
    history(b, conv, null, null);
    assertEquals(2, convOf(b, conv).get("unreadCount").asLong());
    assertEquals("0", str("SELECT last_read_msg_id FROM conversation_members WHERE conversation_id = ? AND user_id = ?", conv, b.userId));

    // DELIVERED → READ cho mọi tin tới m2
    long before = System.currentTimeMillis();
    b.send(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv, "lastReadMessageId", m2));
    JsonNode r = awaitState(a, "READ");
    assertEquals(m2, r.get("upToMessageId").asLong());
    assertEquals(b.userId, r.get("readerId").asLong());
    assertTrue(r.get("updatedAt").asLong() >= before);
    assertEquals(0, convOf(b, conv).get("unreadCount").asLong());
    assertEquals(String.valueOf(m2), str("SELECT last_read_msg_id FROM conversation_members WHERE conversation_id = ? AND user_id = ?", conv, b.userId));
    for (long m : new long[] {m1, m2}) assertEquals("READ", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m, b.userId));
    JsonNode h = history(a, conv, null, null).get("messages");
    assertEquals("READ", h.get(0).get("state").asText());
    assertEquals("READ", h.get(1).get("state").asText());

    // chống lùi: DELIVERED đến muộn sau READ → DB giữ READ, không push
    b.send(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", conv, "messageId", m2));
    sync(b);
    sync(a);
    assertEquals("READ", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m2, b.userId));
    assertEquals(0, a.pending(PacketType.MSG_STATE_UPDATED));
    // READ lặp / con trỏ không lùi
    b.send(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv, "lastReadMessageId", m1));
    sync(b);
    assertEquals(String.valueOf(m2), str("SELECT last_read_msg_id FROM conversation_members WHERE conversation_id = ? AND user_id = ?", conv, b.userId));

    // phân quyền / dữ liệu sai
    expectError(ErrorCode.ERR_CHAT_001, c.call(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv, "lastReadMessageId", m2)));
    expectError(ErrorCode.ERR_CHAT_001, c.call(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", conv, "messageId", m2)));
    expectError(ErrorCode.ERR_CHAT_003, b.call(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv, "lastReadMessageId", 987_654_321L)));
    expectError(ErrorCode.ERR_CHAT_002, b.call(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv)));
  }

  @Test
  void receipts_group_perRecipient_aggregateIsHighest() throws Exception {
    User ua = newUser("An"), ub = newUser("Binh"), uc = newUser("Chi");
    TestClient a = login(ua), b = login(ub), c = login(uc);
    long conv = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST receipts", "memberIds", List.of(b.userId, c.userId)))).payload().get("conversationId").asLong();
    long m = expect(PacketType.MSG_ACK, a.call(PacketType.GROUP_MSG_SEND, groupMsg(uuid(), conv, "xin chào cả nhóm"))).payload().get("messageId").asLong();
    b.awaitPush(PacketType.GROUP_MSG_RECEIVE);
    c.awaitPush(PacketType.GROUP_MSG_RECEIVE);
    assertEquals(2, count("SELECT COUNT(*) FROM message_receipts WHERE message_id = ? AND state = 'SENT'", m));

    b.send(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", conv, "messageId", m));
    assertEquals(b.userId, awaitState(a, "DELIVERED").get("readerId").asLong());
    assertEquals("DELIVERED", lastOwnState(a, conv));
    c.send(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv, "lastReadMessageId", m));
    assertEquals(c.userId, awaitState(a, "READ").get("readerId").asLong());
    assertEquals("READ", lastOwnState(a, conv), "trạng thái tổng hợp = cao nhất trong các người nhận");
    assertEquals("DELIVERED", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m, b.userId), "mỗi người nhận có trạng thái riêng");
    assertEquals("READ", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m, c.userId));
    // Bình đọc sau cùng; DELIVERED muộn của Chi không kéo lùi
    b.send(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", conv, "lastReadMessageId", m));
    assertEquals(b.userId, awaitState(a, "READ").get("readerId").asLong());
    c.send(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", conv, "messageId", m));
    sync(c);
    assertEquals("READ", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", m, c.userId));
    // người gửi không có receipt của chính mình; người nhận không thấy "state" ở tin của người khác
    assertEquals(0, count("SELECT COUNT(*) FROM message_receipts WHERE message_id = ? AND user_id = ?", m, a.userId));
    assertNull(history(b, conv, null, null).get("messages").get(0).get("state"));
    JsonNode lastMsg = convOf(a, conv).get("lastMessage");
    assertEquals("READ", lastMsg.get("state").asText());
  }

  static String lastOwnState(TestClient c, long conv) throws Exception {
    JsonNode msgs = history(c, conv, null, null).get("messages");
    return msgs.get(msgs.size() - 1).get("state").asText();
  }

  // ===================================================== Nhận tin lúc offline → đăng nhập lại: DELIVERED hàng loạt

  @Test
  void offlineMessages_markedDeliveredInBulkOnLogin_monotonic() throws Exception {
    User ua = newUser("An"), ub = newUser("Binh"), uc = newUser("Chi");
    TestClient a = login(ua), b = login(ub), c = login(uc);
    long convA = sendP2p(a, b.userId, "m0").get("conversationId").asLong();
    long m0 = ids(history(b, convA, null, null).get("messages")).get(0);
    b.awaitPush(PacketType.P2P_MSG_RECEIVE);
    b.send(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", convA, "lastReadMessageId", m0)); // m0 đã READ
    sync(b);
    b.close();
    awaitPresence(a, b.userId, "OFFLINE");

    long m1 = sendP2p(a, b.userId, "offline 1").get("messageId").asLong();
    long m2 = sendP2p(a, b.userId, "offline 2").get("messageId").asLong();
    JsonNode ackC = sendP2p(c, b.userId, "offline từ Chi");
    long convC = ackC.get("conversationId").asLong();
    assertEquals(3, count("SELECT COUNT(*) FROM message_receipts WHERE user_id = ? AND state = 'SENT'", b.userId));

    TestClient b2 = login(ub); // đăng nhập lại → server tự đánh dấu DELIVERED
    JsonNode fromA = awaitState(a, "DELIVERED");
    assertEquals(convA, fromA.get("conversationId").asLong());
    assertEquals(m2, fromA.get("upToMessageId").asLong());
    assertEquals(b.userId, fromA.get("readerId").asLong());
    JsonNode fromC = awaitState(c, "DELIVERED");
    assertEquals(convC, fromC.get("conversationId").asLong());
    assertEquals(ackC.get("messageId").asLong(), fromC.get("upToMessageId").asLong());

    assertEquals(0, count("SELECT COUNT(*) FROM message_receipts WHERE user_id = ? AND state = 'SENT'", b.userId));
    assertEquals(3, count("SELECT COUNT(*) FROM message_receipts WHERE user_id = ? AND state = 'DELIVERED'", b.userId));
    assertEquals("READ", str("SELECT state FROM message_receipts WHERE user_id = ? AND message_id = ?", b.userId, m0), "READ không bị lùi về DELIVERED");
    assertEquals("DELIVERED", str("SELECT state FROM message_receipts WHERE user_id = ? AND message_id = ?", b.userId, m1));

    // người gửi mở lịch sử thấy trạng thái tổng hợp mới
    JsonNode msgs = history(a, convA, null, null).get("messages");
    assertEquals("DELIVERED", msgs.get(msgs.size() - 1).path("state").asText());
    sync(b2);
  }
}
