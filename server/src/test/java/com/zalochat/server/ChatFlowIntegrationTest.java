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

/** Milestone 3 (F02, F03, F05, F06, F11, F12) qua ControlServer thật (TLS) + MySQL thật. */
class ChatFlowIntegrationTest extends ChatTestBase {

  // ======================================================== 1. P2P (F02)

  @Test
  void p2p_online_offline_idempotent() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi");
    TestClient a = login(an), b = login(binh);

    String cmid = uuid();
    JsonNode ack = expect(PacketType.MSG_ACK, a.call(PacketType.P2P_MSG_SEND, p2p(cmid, b.userId, "Chào Bình " + LAUGH))).payload();
    assertEquals("SENT", ack.get("state").asText());
    assertEquals(cmid, ack.get("clientMsgId").asText());
    long convId = ack.get("conversationId").asLong();

    JsonNode recv = b.awaitPush(PacketType.P2P_MSG_RECEIVE).payload();
    assertEquals("Chào Bình " + LAUGH, recv.get("content").asText());
    assertEquals(a.userId, recv.get("sender").get("userId").asLong());
    assertEquals(an.username(), recv.get("sender").get("username").asText());
    assertEquals(ack.get("messageId").asLong(), recv.get("messageId").asLong());
    assertEquals(convId, recv.get("conversationId").asLong());
    assertTrue(recv.get("attachment").isNull());

    // retry cùng clientMsgId → cùng MSG_ACK, không có bản ghi mới, người nhận không bị đẩy lần 2
    JsonNode again = expect(PacketType.MSG_ACK, a.call(PacketType.P2P_MSG_SEND, p2p(cmid, b.userId, "Chào Bình " + LAUGH))).payload();
    assertEquals(ack.get("messageId").asLong(), again.get("messageId").asLong());
    assertEquals(ack.get("serverTimeMs").asLong(), again.get("serverTimeMs").asLong());
    assertEquals(1, count("SELECT COUNT(*) FROM messages WHERE sender_id = ? AND client_msg_id = ?", a.userId, cmid));
    expect(PacketType.PONG, b.call(PacketType.PING, Map.of()));
    assertEquals(0, b.pending(PacketType.P2P_MSG_RECEIVE), "retry không được đẩy trùng");

    // receipt khởi đầu SENT cho người nhận
    assertEquals("SENT", str("SELECT state FROM message_receipts WHERE message_id = ? AND user_id = ?", ack.get("messageId").asLong(), b.userId));

    // người nhận offline: tin vẫn lưu, đăng nhập lại thấy tin + unread
    JsonNode offAck = sendP2p(a, chi.id(), "Chi ơi offline à?");
    TestClient c = login(chi);
    JsonNode conv = convOf(c, offAck.get("conversationId").asLong());
    assertNotNull(conv);
    assertEquals(1, conv.get("unreadCount").asLong());
    assertEquals("Chi ơi offline à?", conv.get("lastMessage").get("content").asText());
    assertEquals("P2P", conv.get("type").asText());
    assertEquals(2, conv.get("members").size());
    long offConv = conv.get("conversationId").asLong();
    JsonNode h = history(c, offConv, null, null);
    assertEquals(List.of(offAck.get("messageId").asLong()), ids(h.get("messages")));
    assertEquals(1, convOf(c, offConv).get("unreadCount").asLong(), "HISTORY_FETCH không còn tự đánh dấu đã đọc");
    c.send(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", offConv, "lastReadMessageId", offAck.get("messageId").asLong()));
    assertEquals(0, convOf(c, offConv).get("unreadCount").asLong(), "MSG_READ_RECEIPT → hết unread");

    // người nhận không tồn tại / chính mình / sai định dạng
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.P2P_MSG_SEND, p2p(uuid(), 987_654_321L, "x")));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.P2P_MSG_SEND, p2p(uuid(), a.userId, "x")));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.P2P_MSG_SEND, p2p("khong-phai-uuid", b.userId, "x")));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.P2P_MSG_SEND, p2p(uuid(), b.userId, "   ")));
  }

  @Test
  void p2p_concurrentFirstMessagesShareOneConversation() throws Exception {
    User dung = newUser("Dung"), eva = newUser("Eva");
    TestClient d = login(dung), e = login(eva);
    CyclicBarrier barrier = new CyclicBarrier(2);
    ExecutorService ex = Executors.newFixedThreadPool(2);
    try {
      Future<JsonNode> f1 = ex.submit(() -> { barrier.await(); return sendP2p(d, e.userId, "d->e"); });
      Future<JsonNode> f2 = ex.submit(() -> { barrier.await(); return sendP2p(e, d.userId, "e->d"); });
      long c1 = f1.get().get("conversationId").asLong();
      long c2 = f2.get().get("conversationId").asLong();
      assertEquals(c1, c2);
    } finally {
      ex.shutdownNow();
    }
    String key = Math.min(d.userId, e.userId) + ":" + Math.max(d.userId, e.userId);
    assertEquals(1, count("SELECT COUNT(*) FROM conversations WHERE p2p_pair_key = ?", key));
    assertEquals(2, count("SELECT COUNT(*) FROM messages m JOIN conversations c ON c.conversation_id = m.conversation_id WHERE c.p2p_pair_key = ?", key));
    assertEquals(2, count("SELECT COUNT(*) FROM conversation_members cm JOIN conversations c ON c.conversation_id = cm.conversation_id WHERE c.p2p_pair_key = ?", key));
  }

  // ======================================================== 2. Group (F03)

  @Test
  void group_lifecycle_permissions_fanout() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi"), dung = newUser("Dung"), eva = newUser("Eva");
    TestClient a = login(an), b = login(binh), c = login(chi), d = login(dung);

    // validate tạo nhóm
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_CREATE, Map.of("name", " ", "memberIds", List.of(b.userId, c.userId))));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_CREATE, Map.of("name", "x".repeat(101), "memberIds", List.of(b.userId, c.userId))));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST g", "memberIds", List.of(b.userId))));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST g", "memberIds", List.of(b.userId, a.userId))));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST g", "memberIds", List.of(b.userId, 987_654_321L))));

    JsonNode created = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST Nhóm Đồ Án", "memberIds", List.of(b.userId, c.userId)))).payload();
    long conv = created.get("conversationId").asLong();
    assertEquals(a.userId, created.get("ownerId").asLong());
    assertEquals(3, created.get("members").size());
    assertEquals("OWNER", created.get("members").get(0).get("role").asText());
    assertEquals(conv, b.awaitPush(PacketType.GROUP_CREATED).payload().get("conversationId").asLong());
    assertEquals(conv, c.awaitPush(PacketType.GROUP_CREATED).payload().get("conversationId").asLong());
    assertEquals(1, count("SELECT COUNT(*) FROM messages WHERE conversation_id = ? AND msg_type = 'SYSTEM'", conv));

    // fan-out tin nhóm: mọi thành viên online nhận, người gửi chỉ nhận ACK
    String cmid = uuid();
    JsonNode ack = expect(PacketType.MSG_ACK, b.call(PacketType.GROUP_MSG_SEND, groupMsg(cmid, conv, "Họp nhóm lúc 9h " + FIRE))).payload();
    for (TestClient t : List.of(a, c)) {
      JsonNode m = t.awaitPush(PacketType.GROUP_MSG_RECEIVE).payload();
      assertEquals("Họp nhóm lúc 9h " + FIRE, m.get("content").asText());
      assertEquals(b.userId, m.get("sender").get("userId").asLong());
      assertEquals(ack.get("messageId").asLong(), m.get("messageId").asLong());
    }
    expect(PacketType.PONG, b.call(PacketType.PING, Map.of()));
    assertEquals(0, b.pending(PacketType.GROUP_MSG_RECEIVE), "người gửi không nhận lại tin của mình");
    assertEquals(2, count("SELECT COUNT(*) FROM message_receipts WHERE message_id = ? AND state = 'SENT'", ack.get("messageId").asLong()));
    // retry trùng clientMsgId
    assertEquals(ack.get("messageId").asLong(), b.call(PacketType.GROUP_MSG_SEND, groupMsg(cmid, conv, "Họp nhóm lúc 9h " + FIRE)).payload().get("messageId").asLong());
    assertEquals(1, count("SELECT COUNT(*) FROM messages WHERE sender_id = ? AND client_msg_id = ?", b.userId, cmid));

    // người ngoài nhóm bị từ chối (đọc, gửi, reaction)
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.GROUP_MSG_SEND, groupMsg(uuid(), conv, "lén")));
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.HISTORY_FETCH, Map.of("conversationId", conv)));
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", ack.get("messageId").asLong(), "emojiCode", LAUGH)));
    expect(PacketType.PONG, d.call(PacketType.PING, Map.of()));
    assertEquals(0, d.pending(PacketType.GROUP_MSG_RECEIVE));

    // phân quyền: MEMBER không được thêm/xóa
    expectError(ErrorCode.ERR_CHAT_001, b.call(PacketType.GROUP_ADD_MEMBER, Map.of("conversationId", conv, "targetUserId", d.userId)));
    expectError(ErrorCode.ERR_CHAT_001, b.call(PacketType.GROUP_REMOVE_MEMBER, Map.of("conversationId", conv, "targetUserId", c.userId)));
    // OWNER thêm Dũng
    JsonNode added = expect(PacketType.GROUP_MEMBER_UPDATED, a.call(PacketType.GROUP_ADD_MEMBER, Map.of("conversationId", conv, "targetUserId", d.userId))).payload();
    assertEquals("ADD", added.get("action").asText());
    assertEquals("ADD", awaitAction(d, "ADD").get("action").asText());
    assertEquals("ADD", awaitAction(b, "ADD").get("action").asText());
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_ADD_MEMBER, Map.of("conversationId", conv, "targetUserId", d.userId)));
    expect(PacketType.MSG_ACK, d.call(PacketType.GROUP_MSG_SEND, groupMsg(uuid(), conv, "Dũng vào rồi")));
    // OWNER xóa Dũng; Dũng bị báo và không gửi được nữa; không xóa được OWNER / chính mình
    expect(PacketType.GROUP_MEMBER_UPDATED, a.call(PacketType.GROUP_REMOVE_MEMBER, Map.of("conversationId", conv, "targetUserId", d.userId)));
    assertEquals(d.userId, awaitAction(d, "REMOVE").get("targetUserId").asLong());
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.GROUP_MSG_SEND, groupMsg(uuid(), conv, "lén 2")));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_REMOVE_MEMBER, Map.of("conversationId", conv, "targetUserId", a.userId)));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.GROUP_REMOVE_MEMBER, Map.of("conversationId", conv, "targetUserId", d.userId)));

    // Owner rời → quyền chuyển cho thành viên vào sớm nhất còn lại (Bình: cùng ms với Chi nhưng user_id nhỏ hơn; Eva vào sau)
    Thread.sleep(5);
    expect(PacketType.GROUP_MEMBER_UPDATED, a.call(PacketType.GROUP_ADD_MEMBER, Map.of("conversationId", conv, "targetUserId", loginId(eva))));
    JsonNode left = expect(PacketType.GROUP_MEMBER_UPDATED, a.call(PacketType.GROUP_LEAVE, Map.of("conversationId", conv))).payload();
    assertEquals("LEAVE", left.get("action").asText());
    assertEquals(b.userId, left.get("newOwnerId").asLong());
    JsonNode leavePush = awaitAction(b, "LEAVE");
    assertEquals(a.userId, leavePush.get("targetUserId").asLong());
    JsonNode changed = awaitAction(b, "OWNER_CHANGED");
    assertEquals(b.userId, changed.get("newOwnerId").asLong());
    assertEquals("OWNER", str("SELECT role FROM conversation_members WHERE conversation_id = ? AND user_id = ?", conv, b.userId));
    assertEquals(String.valueOf(b.userId), str("SELECT owner_id FROM conversations WHERE conversation_id = ?", conv));
    expectError(ErrorCode.ERR_CHAT_001, a.call(PacketType.GROUP_MSG_SEND, groupMsg(uuid(), conv, "đã rời")));
    expectError(ErrorCode.ERR_CHAT_001, a.call(PacketType.GROUP_LEAVE, Map.of("conversationId", conv)));
    assertNull(convOf(a, conv), "người đã rời không còn thấy nhóm trong danh sách");

    // mọi người rời hết → nhóm bị xóa
    expect(PacketType.GROUP_MEMBER_UPDATED, b.call(PacketType.GROUP_LEAVE, Map.of("conversationId", conv)));
    expect(PacketType.GROUP_MEMBER_UPDATED, c.call(PacketType.GROUP_LEAVE, Map.of("conversationId", conv)));
    TestClient e = login(eva);
    expect(PacketType.GROUP_MEMBER_UPDATED, e.call(PacketType.GROUP_LEAVE, Map.of("conversationId", conv)));
    assertEquals(0, count("SELECT COUNT(*) FROM conversations WHERE conversation_id = ?", conv));
  }

  static long loginId(User u) {
    return u.id();
  }

  /** Bỏ qua các GROUP_MEMBER_UPDATED khác cho tới khi gặp action mong muốn. */
  static JsonNode awaitAction(TestClient c, String action) {
    for (Packet p; (p = c.awaitPush(PacketType.GROUP_MEMBER_UPDATED)) != null; ) {
      if (action.equals(p.payload().get("action").asText())) return p.payload();
    }
    return fail("không nhận được GROUP_MEMBER_UPDATED " + action);
  }

  static JsonNode awaitReaction(TestClient c, String emoji) {
    for (Packet p; (p = c.awaitPush(PacketType.MSG_REACTION_UPDATED)) != null; ) {
      if (emoji.equals(p.payload().get("emojiCode").asText())) return p.payload();
    }
    return fail("không nhận được MSG_REACTION_UPDATED " + emoji);
  }

  // ======================================================== 3. Emoji & Reaction (F05)

  @Test
  void emoji4Byte_and_reactions() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), dung = newUser("Dung");
    TestClient a = login(an), b = login(binh), d = login(dung);
    String text = LAUGH + HEART + FIRE + " xin chào";
    JsonNode ack = sendP2p(a, b.userId, text);
    long conv = ack.get("conversationId").asLong();
    long msg = ack.get("messageId").asLong();
    assertEquals(text, b.awaitPush(PacketType.P2P_MSG_RECEIVE).payload().get("content").asText());
    assertEquals(text, history(b, conv, null, null).get("messages").get(0).get("content").asText(), "đọc lại từ MySQL không bị ????");
    assertEquals(text, str("SELECT content FROM messages WHERE message_id = ?", msg));

    // thả: Bình 😂 → An thấy; An 😢 (khác emoji nhưng cùng "nhóm" ký tự ngoài BMP) và ❤ (không FE0F → chuẩn hóa)
    JsonNode r1 = expect(PacketType.MSG_REACTION_UPDATED, b.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", LAUGH))).payload();
    assertEquals("ADD", r1.get("action").asText());
    assertEquals(1, r1.get("summary").get(LAUGH).asInt());
    JsonNode push1 = a.awaitPush(PacketType.MSG_REACTION_UPDATED).payload();
    assertEquals(b.userId, push1.get("userId").asLong());
    assertEquals(LAUGH, push1.get("emojiCode").asText());

    JsonNode r2 = expect(PacketType.MSG_REACTION_UPDATED, a.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", SAD))).payload();
    assertEquals(2, r2.get("summary").size(), "😂 và 😢 phải là hai emoji khác nhau (collation utf8mb4_bin)");
    assertEquals(1, r2.get("summary").get(SAD).asInt());
    JsonNode r3 = expect(PacketType.MSG_REACTION_UPDATED, a.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", HEART_BARE))).payload();
    assertEquals(HEART, r3.get("emojiCode").asText());
    assertEquals(3, r3.get("summary").size());
    assertEquals(3, awaitReaction(b, HEART).get("summary").size(), "Bình thấy ❤ của An (đã chuẩn hóa có U+FE0F)");

    JsonNode hist = history(a, conv, null, null).get("messages").get(0);
    assertEquals(3, hist.get("reactions").size());
    assertEquals(2, hist.get("myReactions").size());

    // gỡ: Bình bấm lại 😂 → REMOVE, số lượng đồng bộ
    JsonNode r4 = expect(PacketType.MSG_REACTION_UPDATED, b.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", LAUGH))).payload();
    assertEquals("REMOVE", r4.get("action").asText());
    assertNull(r4.get("summary").get(LAUGH));
    assertEquals(2, r4.get("summary").size());
    assertEquals(2, count("SELECT COUNT(*) FROM message_reactions WHERE message_id = ? AND user_id = ?", msg, a.userId));
    assertEquals(0, count("SELECT COUNT(*) FROM message_reactions WHERE message_id = ? AND user_id = ?", msg, b.userId));

    // không hợp lệ / ngoài quyền / không tồn tại
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", PIZZA)));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", LAUGH.repeat(5))));
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", msg, "emojiCode", LAUGH)));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", conv, "messageId", 987_654_321L, "emojiCode", LAUGH)));
  }

  // ======================================================== 4. History & Search (F06)

  @Test
  void cursorPagination_limitClamp_and_search() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), dung = newUser("Dung");
    TestClient a = login(an), b = login(binh), d = login(dung);
    List<Long> all = new ArrayList<>();
    long conv = 0;
    for (int i = 1; i <= 60; i++) {
      JsonNode ack = sendP2p(a, b.userId, "m" + i);
      conv = ack.get("conversationId").asLong();
      all.add(ack.get("messageId").asLong());
    }

    JsonNode page1 = history(b, conv, null, 10);
    assertEquals(all.subList(50, 60), ids(page1.get("messages")), "trang đầu: 10 tin mới nhất, thứ tự tăng dần");
    assertTrue(page1.get("hasMore").asBoolean());
    long cursor = page1.get("nextCursorId").asLong();
    assertEquals(all.get(50), cursor);

    // tin mới chèn vào giữa 2 lần tải không làm lặp/nhảy tin
    for (int i = 61; i <= 63; i++) all.add(sendP2p(a, b.userId, "m" + i).get("messageId").asLong());
    JsonNode page2 = history(b, conv, cursor, 10);
    assertEquals(all.subList(40, 50), ids(page2.get("messages")));
    assertTrue(page2.get("hasMore").asBoolean());

    // ép limit trong [1..50]
    assertEquals(50, history(b, conv, null, 1000).get("messages").size());
    assertEquals(1, history(b, conv, null, 0).get("messages").size());
    assertEquals(1, history(b, conv, null, -5).get("messages").size());
    assertEquals(30, history(b, conv, null, null).get("messages").size());

    // duyệt hết bằng cursor: đủ 63 tin, không trùng, đúng thứ tự
    List<Long> collected = new ArrayList<>();
    Long before = null;
    for (int guard = 0; guard < 10; guard++) {
      JsonNode h = history(b, conv, before, 50);
      collected.addAll(0, ids(h.get("messages")));
      if (!h.get("hasMore").asBoolean()) {
        assertTrue(h.get("nextCursorId").isNull());
        break;
      }
      before = h.get("nextCursorId").asLong();
    }
    assertEquals(all, collected);

    // tìm kiếm: FULLTEXT (từ >= 3 ký tự), LIKE (từ ngắn), ký tự đặc biệt LIKE bị escape, chỉ trong hội thoại của mình
    long hit = sendP2p(a, b.userId, "Họp nhóm lúc 9h sáng mai nhé").get("messageId").asLong();
    JsonNode s1 = expect(PacketType.HISTORY_SEARCH_RESULT, b.call(PacketType.HISTORY_SEARCH, Map.of("conversationId", conv, "keyword", "họp nhóm", "limit", 20))).payload();
    assertEquals(List.of(hit), ids(s1.get("results")));
    assertTrue(s1.get("results").get(0).get("snippet").asText().contains("Họp nhóm"));
    assertEquals(hit, expect(PacketType.HISTORY_SEARCH_RESULT, b.call(PacketType.HISTORY_SEARCH, Map.of("conversationId", conv, "keyword", "9h"))).payload().get("results").get(0).get("messageId").asLong());
    assertEquals(0, expect(PacketType.HISTORY_SEARCH_RESULT, b.call(PacketType.HISTORY_SEARCH, Map.of("conversationId", conv, "keyword", "%"))).payload().get("results").size());
    expectError(ErrorCode.ERR_CHAT_002, b.call(PacketType.HISTORY_SEARCH, Map.of("conversationId", conv, "keyword", "  ")));
    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.HISTORY_SEARCH, Map.of("conversationId", conv, "keyword", "họp")));
    Map<String, Object> global = new HashMap<>();
    global.put("conversationId", null);
    global.put("keyword", "họp nhóm");
    assertEquals(0, expect(PacketType.HISTORY_SEARCH_RESULT, d.call(PacketType.HISTORY_SEARCH, global)).payload().get("results").size(), "không lộ tin của hội thoại người khác");
    assertEquals(1, expect(PacketType.HISTORY_SEARCH_RESULT, b.call(PacketType.HISTORY_SEARCH, global)).payload().get("results").size());
  }

  // ======================================================== 5. Sender / Time / Profile (F11, F12)

  @Test
  void zeroTrustSender_serverTime_profileUpdate_userSearch() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi");
    TestClient a = login(an), b = login(binh), c = login(chi);

    // giả mạo senderId + timestamp client
    Map<String, Object> forged = p2p(uuid(), b.userId, "tôi là Chi");
    forged.put("senderId", c.userId);
    forged.put("serverTimeMs", 1L);
    long before = System.currentTimeMillis();
    String id = uuid();
    a.sendPacket(new Packet(id, PacketType.P2P_MSG_SEND, 1L, com.zalochat.shared.util.JsonUtil.toTree(forged)));
    Packet ackPkt = a.read();
    long after = System.currentTimeMillis();
    JsonNode ack = expect(PacketType.MSG_ACK, ackPkt).payload();
    long msg = ack.get("messageId").asLong();
    assertEquals(String.valueOf(a.userId), str("SELECT sender_id FROM messages WHERE message_id = ?", msg), "luôn lưu session.getUserId()");
    JsonNode recv = b.awaitPush(PacketType.P2P_MSG_RECEIVE).payload();
    assertEquals(a.userId, recv.get("sender").get("userId").asLong());
    long t = ack.get("serverTimeMs").asLong();
    assertTrue(t >= before && t <= after, "giờ do server sinh, bỏ qua timestamp=1 của client");
    assertEquals(String.valueOf(t), str("SELECT server_time_ms FROM messages WHERE message_id = ?", msg));
    assertEquals(t, recv.get("serverTimeMs").asLong());
    // senderId giả trong tin nhóm cũng bị bỏ qua
    long conv = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, Map.of("name", "TEST fake", "memberIds", List.of(b.userId, c.userId)))).payload().get("conversationId").asLong();
    Map<String, Object> gm = groupMsg(uuid(), conv, "giả mạo nhóm");
    gm.put("senderId", b.userId);
    long gid = expect(PacketType.MSG_ACK, a.call(PacketType.GROUP_MSG_SEND, gm)).payload().get("messageId").asLong();
    assertEquals(String.valueOf(a.userId), str("SELECT sender_id FROM messages WHERE message_id = ?", gid));

    // tìm user: không trả về chính mình, trả đúng hồ sơ
    JsonNode users = expect(PacketType.USER_SEARCH_RESULT, b.call(PacketType.USER_SEARCH, Map.of("keyword", an.username()))).payload().get("users");
    assertEquals(1, users.size());
    assertEquals(a.userId, users.get(0).get("userId").asLong());
    assertEquals(0, expect(PacketType.USER_SEARCH_RESULT, b.call(PacketType.USER_SEARCH, Map.of("keyword", binh.username()))).payload().get("users").size());
    assertEquals(0, expect(PacketType.USER_SEARCH_RESULT, b.call(PacketType.USER_SEARCH, Map.of("keyword", ""))).payload().get("users").size());

    // PROFILE_UPDATE: validate, lưu, đẩy cho người chung hội thoại, tin sau mang tên mới
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.PROFILE_UPDATE, Map.of("displayName", "  ")));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.PROFILE_UPDATE, Map.of("displayName", "x".repeat(101))));
    String newName = "Nguyễn Văn An " + cp(0x1F600);
    JsonNode upd = expect(PacketType.USER_PROFILE_UPDATED, a.call(PacketType.PROFILE_UPDATE, Map.of("displayName", "  " + newName + "  "))).payload();
    assertEquals(newName, upd.get("displayName").asText());
    assertEquals(a.userId, upd.get("userId").asLong());
    assertEquals(newName, b.awaitPush(PacketType.USER_PROFILE_UPDATED).payload().get("displayName").asText());
    assertEquals(newName, str("SELECT display_name FROM users WHERE user_id = ?", a.userId));
    sendP2p(a, b.userId, "tên mới");
    assertEquals(newName, b.awaitPush(PacketType.P2P_MSG_RECEIVE).payload().get("sender").get("displayName").asText());
  }
}
