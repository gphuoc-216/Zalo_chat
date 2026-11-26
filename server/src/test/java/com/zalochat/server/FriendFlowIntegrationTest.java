package com.zalochat.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.server.dao.FriendDAO;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Phiên 1: bạn bè qua Gmail — tìm kiếm, mời, đẩy real-time, chấp nhận/từ chối/hủy, ghép đôi chéo, xóa bạn, tạo nhóm từ danh sách bạn. */
class FriendFlowIntegrationTest extends ChatTestBase {

  static void sql(String stmt, Object... args) throws Exception {
    try (Connection c = pool.getConnection()) {
      update(c, stmt, args);
    }
  }

  static Map<String, Object> target(Long id) {
    Map<String, Object> m = new HashMap<>();
    m.put("targetUserId", id);
    return m;
  }

  static Map<String, Object> respond(long id, String action) {
    return Map.of("targetUserId", id, "action", action);
  }

  static String emailOf(User u) throws Exception {
    return str("SELECT email FROM users WHERE user_id = ?", u.id());
  }

  static JsonNode search(TestClient c, String keyword) throws Exception {
    return expect(PacketType.USER_SEARCH_RESULT, c.call(PacketType.USER_SEARCH_REQUEST, Map.of("keyword", keyword))).payload().get("users");
  }

  static JsonNode hit(JsonNode users, long userId) {
    for (JsonNode u : users) if (u.get("userId").asLong() == userId) return u;
    return null;
  }

  static JsonNode status(Packet p, long aboutUser, String relation) {
    expect(PacketType.FRIEND_STATUS_UPDATED, p);
    assertEquals(aboutUser, p.payload().get("userId").asLong());
    assertEquals(relation, p.payload().get("relation").asText());
    return p.payload();
  }

  static JsonNode list(TestClient c) throws Exception {
    return expect(PacketType.FRIEND_LIST_RESULT, c.call(PacketType.FRIEND_LIST_FETCH, Map.of())).payload();
  }

  static long rows(long a, long b) throws Exception {
    return count("SELECT COUNT(*) FROM friendships WHERE user_low_id = ? AND user_high_id = ?", Math.min(a, b), Math.max(a, b));
  }

  /** a mời b, b chấp nhận (cả hai đang online). */
  static void befriend(TestClient a, TestClient b) throws Exception {
    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    assertNotNull(b.awaitPush(PacketType.FRIEND_REQUEST_INCOMING));
    status(b.call(PacketType.FRIEND_REQUEST_RESPOND, respond(a.userId, "ACCEPT")), a.userId, "ACCEPTED");
    status(a.awaitPush(PacketType.FRIEND_STATUS_UPDATED), b.userId, "ACCEPTED");
  }

  // ------------------------------------------------------------ 1. tìm kiếm

  @Test
  void search_byGmail_username_displayName_excludesSelfUnverifiedAndPartialEmail() throws Exception {
    String tag = "Zq" + uuid().substring(0, 6);
    User an = newUser("An " + tag), binh = newUser("Binh " + tag), chi = newUser("Chi " + tag);
    sql("UPDATE users SET is_verified = 0 WHERE user_id = ?", chi.id());
    TestClient a = login(an);

    JsonNode byMail = search(a, emailOf(binh));
    assertEquals(1, byMail.size());
    JsonNode h = hit(byMail, binh.id());
    assertEquals("NONE", h.get("relation").asText());
    assertEquals("OFFLINE", h.get("status").asText());
    assertEquals(binh.username(), h.get("username").asText());
    assertFalse(h.has("email"), "kết quả tìm kiếm không lộ Gmail");
    assertNotNull(hit(search(a, emailOf(binh).toUpperCase()), binh.id()), "Gmail không phân biệt hoa thường");

    assertEquals(0, search(a, "@chat.zalochat.test").size(), "Gmail chỉ khớp chính xác, không dò theo đuôi");
    assertNotNull(hit(search(a, binh.username().substring(0, 8)), binh.id()), "username khớp một phần");
    JsonNode byName = search(a, tag);
    assertNotNull(hit(byName, binh.id()), "display_name khớp một phần");
    assertNull(hit(byName, an.id()), "loại trừ chính mình");
    assertNull(hit(byName, chi.id()), "loại trừ user chưa xác thực");
    assertEquals(0, search(a, emailOf(chi)).size());
    assertEquals(0, search(a, "   ").size());
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.USER_SEARCH_REQUEST, Map.of("keyword", "x".repeat(101))));
  }

  // --------------------------------------------- 2. mời → push → chấp nhận

  @Test
  void request_pushesRealtime_accept_updatesBothSides_andLists() throws Exception {
    User an = newUser("An"), binh = newUser("Binh");
    TestClient a = login(an), b = login(binh);

    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    JsonNode incoming = b.awaitPush(PacketType.FRIEND_REQUEST_INCOMING).payload();
    assertEquals(a.userId, incoming.get("userId").asLong());
    assertEquals(an.username(), incoming.get("username").asText());
    assertEquals("An", incoming.get("displayName").asText());
    assertEquals(1, rows(a.userId, b.userId));

    assertEquals("PENDING_RECEIVED", hit(search(b, an.username()), a.userId).get("relation").asText());
    assertEquals("PENDING_SENT", hit(search(a, emailOf(binh)), b.userId).get("relation").asText());
    JsonNode bl = list(b);
    assertEquals(0, bl.get("friends").size());
    assertEquals(1, bl.get("pending").size());
    assertEquals("INCOMING", bl.get("pending").get(0).get("direction").asText());
    assertEquals(a.userId, bl.get("pending").get(0).get("userId").asLong());
    assertEquals("OUTGOING", list(a).get("pending").get(0).get("direction").asText());

    // gửi lại: idempotent, không đẩy lời mời lần 2
    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    list(b);
    assertEquals(0, b.pending(PacketType.FRIEND_REQUEST_INCOMING));
    assertEquals(1, rows(a.userId, b.userId));

    status(b.call(PacketType.FRIEND_REQUEST_RESPOND, respond(a.userId, "ACCEPT")), a.userId, "ACCEPTED");
    status(a.awaitPush(PacketType.FRIEND_STATUS_UPDATED), b.userId, "ACCEPTED");
    assertEquals("ACCEPTED", hit(search(a, binh.username()), b.userId).get("relation").asText());

    JsonNode al = list(a);
    assertEquals(0, al.get("pending").size());
    assertEquals(1, al.get("friends").size());
    JsonNode f = al.get("friends").get(0);
    assertEquals(b.userId, f.get("userId").asLong());
    assertEquals("ONLINE", f.get("status").asText());
    assertEquals(emailOf(binh), f.get("email").asText());
    assertEquals(a.userId, list(b).get("friends").get(0).get("userId").asLong());
    assertEquals(1, count("SELECT COUNT(*) FROM friendships WHERE user_low_id = ? AND user_high_id = ? AND status = 'ACCEPTED'", Math.min(a.userId, b.userId), Math.max(a.userId, b.userId)));
    // đã là bạn: mời lại không đổi gì
    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "ACCEPTED");
  }

  @Test
  void reject_cancel_thenReverseRequest() throws Exception {
    User an = newUser("An"), binh = newUser("Binh");
    TestClient a = login(an), b = login(binh);

    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    b.awaitPush(PacketType.FRIEND_REQUEST_INCOMING);
    status(b.call(PacketType.FRIEND_REQUEST_RESPOND, respond(a.userId, "REJECT")), a.userId, "NONE");
    status(a.awaitPush(PacketType.FRIEND_STATUS_UPDATED), b.userId, "NONE");
    assertEquals(0, rows(a.userId, b.userId));

    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    b.awaitPush(PacketType.FRIEND_REQUEST_INCOMING);
    status(a.call(PacketType.FRIEND_REQUEST_RESPOND, respond(b.userId, "REJECT")), b.userId, "NONE"); // người gửi hủy lời mời
    status(b.awaitPush(PacketType.FRIEND_STATUS_UPDATED), a.userId, "NONE");
    assertEquals(0, rows(a.userId, b.userId));

    // chiều ngược lại: b mời, a chấp nhận → requester_id là b, cặp vẫn chuẩn hóa low < high
    status(b.call(PacketType.FRIEND_REQUEST_SEND, target(a.userId)), a.userId, "PENDING_SENT");
    a.awaitPush(PacketType.FRIEND_REQUEST_INCOMING);
    status(a.call(PacketType.FRIEND_REQUEST_RESPOND, respond(b.userId, "ACCEPT")), b.userId, "ACCEPTED");
    assertEquals(String.valueOf(b.userId), str("SELECT requester_id FROM friendships WHERE user_low_id = ? AND user_high_id = ?", Math.min(a.userId, b.userId), Math.max(a.userId, b.userId)));
  }

  @Test
  void mutualRequests_pairUpAutomatically() throws Exception {
    User an = newUser("An"), binh = newUser("Binh");
    TestClient a = login(an), b = login(binh);

    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    b.awaitPush(PacketType.FRIEND_REQUEST_INCOMING);
    status(b.call(PacketType.FRIEND_REQUEST_SEND, target(a.userId)), a.userId, "ACCEPTED"); // b cũng mời a → tự ACCEPTED
    status(a.awaitPush(PacketType.FRIEND_STATUS_UPDATED), b.userId, "ACCEPTED");
    assertEquals(0, a.pending(PacketType.FRIEND_REQUEST_INCOMING));
    assertEquals(1, rows(a.userId, b.userId));
    assertEquals(1, list(a).get("friends").size());
    assertEquals(0, list(a).get("pending").size());
  }

  @Test
  void removeFriend_updatesBothSides() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi");
    TestClient a = login(an), b = login(binh);
    befriend(a, b);

    status(a.call(PacketType.FRIEND_REMOVE, target(b.userId)), b.userId, "NONE");
    status(b.awaitPush(PacketType.FRIEND_STATUS_UPDATED), a.userId, "NONE");
    assertEquals(0, rows(a.userId, b.userId));
    assertEquals(0, list(a).get("friends").size());
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.FRIEND_REMOVE, target(b.userId))); // đã không còn là bạn
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.FRIEND_REMOVE, target(chi.id()))); // chưa từng là bạn
  }

  // ----------------------------------------------------------------- lỗi

  @Test
  void invalidRequests_returnProperErrors() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi");
    sql("UPDATE users SET is_verified = 0 WHERE user_id = ?", chi.id());
    TestClient a = login(an), b = login(binh);

    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.FRIEND_REQUEST_SEND, target(a.userId))); // tự mời mình
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.FRIEND_REQUEST_SEND, target(null)));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.FRIEND_REQUEST_SEND, target(999_999_999L)));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.FRIEND_REQUEST_SEND, target(chi.id()))); // chưa xác thực
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.FRIEND_REQUEST_RESPOND, respond(b.userId, "MAYBE")));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.FRIEND_REQUEST_RESPOND, respond(b.userId, "ACCEPT"))); // chưa có lời mời

    status(a.call(PacketType.FRIEND_REQUEST_SEND, target(b.userId)), b.userId, "PENDING_SENT");
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.FRIEND_REQUEST_RESPOND, respond(b.userId, "ACCEPT"))); // không tự chấp nhận lời mời của mình
    assertEquals(1, rows(a.userId, b.userId));

    status(b.call(PacketType.FRIEND_REQUEST_RESPOND, respond(a.userId, "ACCEPT")), a.userId, "ACCEPTED");
    expectError(ErrorCode.ERR_CHAT_003, b.call(PacketType.FRIEND_REQUEST_RESPOND, respond(a.userId, "REJECT"))); // đã là bạn → dùng FRIEND_REMOVE

    TestClient anon = new TestClient(server.getPort());
    open.add(anon);
    expectError(ErrorCode.ERR_AUTH_001, anon.call(PacketType.FRIEND_LIST_FETCH, Map.of()));
    expectError(ErrorCode.ERR_AUTH_001, anon.call(PacketType.USER_SEARCH_REQUEST, Map.of("keyword", "abc")));
  }

  // ------------------------------------------------- tạo nhóm từ danh sách bạn

  @Test
  void createGroupFromFriendList() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi"), dung = newUser("Dung");
    TestClient a = login(an), b = login(binh), c = login(chi);
    befriend(a, b);
    befriend(a, c);
    // bạn bè offline: chèn thẳng 1 dòng ACCEPTED (đúng chuẩn hóa low < high)
    sql("INSERT INTO friendships (user_low_id, user_high_id, requester_id, status, created_at, updated_at) VALUES (?, ?, ?, 'ACCEPTED', 1, 1)",
        Math.min(a.userId, dung.id()), Math.max(a.userId, dung.id()), a.userId);

    JsonNode friends = list(a).get("friends");
    assertEquals(3, friends.size());
    List<Long> ids = new ArrayList<>();
    for (JsonNode f : friends) {
      ids.add(f.get("userId").asLong());
      assertEquals(f.get("userId").asLong() == dung.id() ? "OFFLINE" : "ONLINE", f.get("status").asText());
    }
    assertTrue(ids.containsAll(List.of(b.userId, c.userId, dung.id())));

    Map<String, Object> body = new HashMap<>();
    body.put("name", "Nhom ban be");
    body.put("memberIds", ids);
    JsonNode created = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, body)).payload();
    long convId = created.get("conversationId").asLong();
    assertEquals(4, created.get("members").size());
    assertEquals(convId, expect(PacketType.GROUP_CREATED, b.awaitPush(PacketType.GROUP_CREATED)).payload().get("conversationId").asLong());
    JsonNode conv = convOf(c, convId);
    assertNotNull(conv);
    assertEquals("GROUP", conv.get("type").asText());
    assertEquals(4, conv.get("members").size());
  }

  // ------------------------------------------------------------- schema

  @Test
  void schema_pairIsCanonical_checkConstraint_andEnsureIsIdempotent() throws Exception {
    User lo = newUser("Lo"), hi = newUser("Hi");
    assertTrue(lo.id() < hi.id());
    TestClient h = login(hi);
    status(h.call(PacketType.FRIEND_REQUEST_SEND, target(lo.id())), lo.id(), "PENDING_SENT"); // người có id lớn hơn mời trước
    assertEquals(String.valueOf(lo.id()), str("SELECT user_low_id FROM friendships WHERE requester_id = ?", hi.id()));
    assertEquals(String.valueOf(hi.id()), str("SELECT user_high_id FROM friendships WHERE requester_id = ?", hi.id()));

    try (Connection c = pool.getConnection()) {
      assertThrows(Exception.class, () -> update(c, "INSERT INTO friendships (user_low_id, user_high_id, requester_id, status, created_at, updated_at) VALUES (?, ?, ?, 'PENDING', 1, 1)",
          hi.id(), lo.id(), hi.id()), "CHECK user_low_id < user_high_id phải chặn cặp đảo chiều");
    }
    FriendDAO.ensureFriendshipSchema(pool);
    FriendDAO.ensureFriendshipSchema(pool);
    assertEquals(1, rows(lo.id(), hi.id()), "ensure không làm mất dữ liệu cũ");
  }
}
