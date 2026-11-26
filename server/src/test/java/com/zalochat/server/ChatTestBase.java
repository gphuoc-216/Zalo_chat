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

/** Nền chung cho test tích hợp chat: MySQL + ControlServer TLS thật, user tạo thẳng trong DB, dọn sạch ở @AfterAll. */
abstract class ChatTestBase {
  static final String PASSWORD = "Secret@123";
  static final byte[] SECRET = "test-secret-0123456789-0123456789-abcdef".getBytes(StandardCharsets.UTF_8);
  static final String LAUGH = cp(0x1F602); // 😂
  static final String SAD = cp(0x1F622); // 😢
  static final String HEART_BARE = cp(0x2764); // ❤ (không có variation selector)
  static final String HEART = cp(0x2764, 0xFE0F); // ❤️
  static final String FIRE = cp(0x1F525); // 🔥
  static final String PIZZA = cp(0x1F355); // 🍕 (ngoài whitelist)

  static DbPool pool;
  static ControlServer server;
  static MailOtpService mail;
  static javax.net.ssl.SSLContext sslContext;
  static final List<ControlServer> servers = new ArrayList<>();
  static String passwordHash;
  static final List<TestClient> open = new ArrayList<>();

  /** Khởi động thêm 1 ControlServer (cổng ngẫu nhiên) với tham số heartbeat tùy chọn; tự đóng ở @AfterAll. */
  static ControlServer startServer(long scanIntervalMs, long timeoutMs) throws Exception {
    ControlServer s = new ControlServer(sslContext, 0, pool, mail, SECRET, scanIntervalMs, timeoutMs);
    s.start();
    servers.add(s);
    return s;
  }

  static String cp(int... codePoints) {
    return new String(codePoints, 0, codePoints.length);
  }

  @BeforeAll
  static void setUp() throws Exception {
    ServerConfig cfg = ServerConfig.load();
    assumeTrue(System.getenv("DB_PASSWORD") != null, "SKIP: chưa đặt DB_PASSWORD");
    assumeTrue(System.getenv("CHAT_CERT_PASSWORD") != null, "SKIP: chưa đặt CHAT_CERT_PASSWORD");
    assumeTrue(Files.exists(cfg.certPath()) && Files.exists(TestTls.CLIENT_CRT), "SKIP: chưa chạy scripts/gen-certs");
    pool = new DbPool(cfg);
    mail = MailOtpService.from(cfg); // không dùng tới trong test này
    sslContext = SslContextFactory.create(cfg);
    server = startServer(10_000, 45_000);
    passwordHash = HashUtil.bcryptHash(PASSWORD);
  }

  @AfterAll
  static void tearDown() throws Exception {
    for (TestClient c : open) {
      try {
        c.close();
      } catch (Exception ignored) {
        // đã đóng
      }
    }
    for (ControlServer s : servers) s.close();
    if (pool != null) {
      try (Connection c = pool.getConnection()) {
        // conversations.owner_id chỉ SET NULL khi xóa user nên phải xóa hội thoại trước (CASCADE xóa tin/reaction/receipt/thành viên)
        update(c, "DELETE FROM conversations WHERE conversation_id IN (SELECT conversation_id FROM conversation_members cm "
            + "JOIN users u ON u.user_id = cm.user_id WHERE u.email LIKE '%@chat.zalochat.test')");
        update(c, "DELETE FROM users WHERE email LIKE '%@chat.zalochat.test'");
      }
      pool.close();
    }
  }

  // ----------------------------------------------------------------- helpers

  static void update(Connection c, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      ps.executeUpdate();
    }
  }

  static String str(String sql, Object... args) throws Exception {
    try (Connection c = pool.getConnection();
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  static long count(String sql, Object... args) throws Exception {
    return Long.parseLong(str(sql, args));
  }

  /** Tạo user đã xác thực trực tiếp trong DB (bỏ qua OTP — F01 đã có test riêng), chưa đăng nhập. */
  static long[] createUser(String name) throws Exception {
    String username = "c" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    try (Connection c = pool.getConnection();
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO users (username, email, password_hash, display_name, status, is_verified, created_at) VALUES (?, ?, ?, ?, 'OFFLINE', 1, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, username);
      ps.setString(2, username + "@chat.zalochat.test");
      ps.setString(3, passwordHash);
      ps.setString(4, name);
      ps.setLong(5, TimeUtil.nowMs());
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        rs.next();
        return new long[] {rs.getLong(1)};
      }
    }
  }

  record User(long id, String username, String name) {}

  static User newUser(String name) throws Exception {
    long id = createUser(name)[0];
    return new User(id, str("SELECT username FROM users WHERE user_id = ?", id), name);
  }

  static TestClient login(User u) throws Exception {
    return login(u, server);
  }

  static TestClient login(User u, ControlServer on) throws Exception {
    TestClient c = new TestClient(on.getPort());
    open.add(c);
    Packet r = c.call(PacketType.LOGIN_REQUEST, Map.of("username", u.username(), "password", PASSWORD));
    assertEquals(PacketType.LOGIN_RESULT, r.type(), () -> String.valueOf(r.payload()));
    c.userId = r.payload().get("userId").asLong();
    return c;
  }

  static Map<String, Object> p2p(String clientMsgId, long to, String content) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("clientMsgId", clientMsgId);
    m.put("receiverId", to);
    m.put("msgType", "TEXT");
    m.put("content", content);
    m.put("attachmentId", null);
    return m;
  }

  static Map<String, Object> groupMsg(String clientMsgId, long conv, String content) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("clientMsgId", clientMsgId);
    m.put("conversationId", conv);
    m.put("msgType", "TEXT");
    m.put("content", content);
    m.put("attachmentId", null);
    return m;
  }

  static String uuid() {
    return UUID.randomUUID().toString();
  }

  static Packet expect(PacketType type, Packet p) {
    assertEquals(type, p.type(), () -> "payload=" + p.payload());
    return p;
  }

  static void expectError(ErrorCode code, Packet p) {
    assertEquals(PacketType.ERROR, p.type(), () -> "mong đợi " + code + " nhưng nhận " + p.type() + " " + p.payload());
    assertEquals(code.name(), p.payload().get("code").asText());
  }

  /** Gửi P2P và trả MSG_ACK. */
  static JsonNode sendP2p(TestClient from, long to, String content) throws Exception {
    return expect(PacketType.MSG_ACK, from.call(PacketType.P2P_MSG_SEND, p2p(uuid(), to, content))).payload();
  }

  static JsonNode history(TestClient c, long conv, Long before, Integer limit) throws Exception {
    Map<String, Object> m = new HashMap<>();
    m.put("conversationId", conv);
    m.put("beforeMessageId", before);
    m.put("limit", limit);
    return expect(PacketType.HISTORY_RESULT, c.call(PacketType.HISTORY_FETCH, m)).payload();
  }

  static List<Long> ids(JsonNode messages) {
    List<Long> out = new ArrayList<>();
    messages.forEach(m -> out.add(m.get("messageId").asLong()));
    return out;
  }

  static JsonNode convOf(TestClient c, long convId) throws Exception {
    for (JsonNode n : expect(PacketType.CONV_LIST_RESULT, c.call(PacketType.CONV_LIST_FETCH, Map.of())).payload().get("conversations")) {
      if (n.get("conversationId").asLong() == convId) return n;
    }
    return null;
  }
}
