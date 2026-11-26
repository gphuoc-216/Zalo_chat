package com.zalochat.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.config.ServerConfig;
import com.zalochat.server.config.SslContextFactory;
import com.zalochat.server.network.ControlServer;
import com.zalochat.server.service.MailOtpService;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Luồng F01 đầy đủ qua ControlServer thật (TLS) + MySQL thật + SMTP giả. */
class AuthFlowIntegrationTest {
  static final String PASSWORD = "Secret@123";
  static DbPool pool;
  static MockSmtpServer smtp;
  static MailOtpService mail;
  static ControlServer server;

  @BeforeAll
  static void setUp() throws Exception {
    ServerConfig cfg = ServerConfig.load();
    assumeTrue(System.getenv("DB_PASSWORD") != null, "SKIP: chưa đặt DB_PASSWORD");
    assumeTrue(System.getenv("CHAT_CERT_PASSWORD") != null, "SKIP: chưa đặt CHAT_CERT_PASSWORD");
    assumeTrue(Files.exists(cfg.certPath()) && Files.exists(TestTls.CLIENT_CRT), "SKIP: chưa chạy scripts/gen-certs");
    SSLContext serverCtx = SslContextFactory.create(cfg);
    pool = new DbPool(cfg);
    smtp = new MockSmtpServer(serverCtx);
    mail = new MailOtpService("localhost", smtp.port(), MockSmtpServer.USER, MockSmtpServer.PASS, "noreply@zalochat.test",
        TestTls.clientContext().getSocketFactory(), 5, false);
    server = new ControlServer(serverCtx, 0, pool, mail, "test-secret-0123456789-0123456789-abcdef".getBytes(StandardCharsets.UTF_8));
    server.start();
  }

  @AfterAll
  static void tearDown() throws Exception {
    if (server != null) server.close();
    if (pool != null) {
      try (Connection c = pool.getConnection()) {
        exec(c, "DELETE FROM otp_codes WHERE email LIKE '%@zalochat.test'");
        exec(c, "DELETE FROM users WHERE email LIKE '%@zalochat.test'");
      }
      pool.close();
    }
    if (mail != null) mail.close();
    if (smtp != null) smtp.close();
  }

  @BeforeEach
  void reset() {
    smtp.reset();
  }

  // ----------------------------------------------------------------- helpers

  static void exec(Connection c, String sql) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      ps.executeUpdate();
    }
  }

  static String one(String sql, String param) throws Exception {
    try (Connection c = pool.getConnection();
        PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  static String newUsername() {
    return "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  static Map<String, String> registerBody(String username) {
    return Map.of("username", username, "email", username + "@zalochat.test", "displayName", "Nguyen An", "password", PASSWORD);
  }

  static String code(Packet p) {
    return p.payload().path("code").asText();
  }

  static String registerAndVerify(String username) throws Exception {
    try (TestClient c = new TestClient(server.getPort())) {
      assertEquals(PacketType.REGISTER_PENDING_OTP, c.call(PacketType.REGISTER_REQUEST, registerBody(username)).type());
      Packet ok = c.call(PacketType.VERIFY_OTP_REQUEST, Map.of("email", username + "@zalochat.test", "otp", smtp.awaitOtp()));
      assertEquals(PacketType.VERIFY_OTP_OK, ok.type());
    }
    return username;
  }

  static void awaitStatus(String username, String expected) throws Exception {
    for (int i = 0; i < 50; i++) {
      if (expected.equals(one("SELECT status FROM users WHERE username = ?", username))) return;
      Thread.sleep(100);
    }
    assertEquals(expected, one("SELECT status FROM users WHERE username = ?", username));
  }

  // ------------------------------------------------------------------- tests

  @Test
  void fullFlow_register_verify_login_refresh_logout() throws Exception {
    String u = newUsername();
    try (TestClient c = new TestClient(server.getPort())) {
      Packet pending = c.call(PacketType.REGISTER_REQUEST, registerBody(u));
      assertEquals(PacketType.REGISTER_PENDING_OTP, pending.type());
      assertEquals(300, pending.payload().get("expiresInSec").asInt());
      String otp = smtp.awaitOtp();

      // mật khẩu & OTP phải được băm BCrypt cost 12; chưa verify thì chưa login được
      assertTrue(one("SELECT password_hash FROM users WHERE username = ?", u).startsWith("$2a$12$"));
      assertTrue(one("SELECT otp_hash FROM otp_codes WHERE email = ? ORDER BY otp_id DESC LIMIT 1", u + "@zalochat.test").startsWith("$2a$12$"));
      assertEquals("0", one("SELECT is_verified FROM users WHERE username = ?", u));
      assertEquals(ErrorCode.ERR_AUTH_004.name(), code(c.call(PacketType.LOGIN_REQUEST, Map.of("username", u, "password", PASSWORD))));

      String wrong = otp.equals("000000") ? "000001" : "000000";
      assertEquals(ErrorCode.ERR_AUTH_004.name(), code(c.call(PacketType.VERIFY_OTP_REQUEST, Map.of("email", u + "@zalochat.test", "otp", wrong))));
      assertEquals(PacketType.VERIFY_OTP_OK, c.call(PacketType.VERIFY_OTP_REQUEST, Map.of("email", u + "@zalochat.test", "otp", otp)).type());
      assertEquals("1", one("SELECT is_verified FROM users WHERE username = ?", u));

      assertEquals(ErrorCode.ERR_AUTH_002.name(), code(c.call(PacketType.LOGIN_REQUEST, Map.of("username", u, "password", "sai-mat-khau"))));
      Packet login = c.call(PacketType.LOGIN_REQUEST, Map.of("username", u, "password", PASSWORD));
      assertEquals(PacketType.LOGIN_RESULT, login.type());
      assertTrue(login.payload().get("success").asBoolean());
      assertEquals(u, login.payload().get("username").asText());
      assertEquals(3, login.payload().get("transferToken").asText().split("\\.").length);
      awaitStatus(u, "ONLINE");

      assertEquals(PacketType.PONG, c.call(PacketType.PING, Map.of()).type());
      Packet refreshed = c.call(PacketType.TOKEN_REFRESH_REQUEST, Map.of());
      assertEquals(PacketType.TOKEN_REFRESH_RESULT, refreshed.type());
      assertTrue(refreshed.payload().get("expiresAtMs").asLong() > System.currentTimeMillis());

      c.send(PacketType.LOGOUT_REQUEST, Map.of());
      assertNull(c.read(), "server đóng kết nối sau LOGOUT");
    }
    awaitStatus(u, "OFFLINE");
  }

  @Test
  void secondLoginKicksFirstSession() throws Exception {
    String u = registerAndVerify(newUsername());
    Map<String, String> creds = Map.of("username", u, "password", PASSWORD);
    try (TestClient first = new TestClient(server.getPort());
        TestClient second = new TestClient(server.getPort())) {
      assertEquals(PacketType.LOGIN_RESULT, first.call(PacketType.LOGIN_REQUEST, creds).type());
      Packet secondLogin = second.call(PacketType.LOGIN_REQUEST, creds);
      assertEquals(PacketType.LOGIN_RESULT, secondLogin.type());
      second.userId = secondLogin.payload().get("userId").asLong();

      Packet kick = first.read();
      assertNotNull(kick);
      assertEquals(PacketType.FORCE_LOGOUT, kick.type());
      assertNull(first.read(), "phiên cũ bị đóng sau FORCE_LOGOUT");

      Thread.sleep(500); // cleanup phiên cũ KHÔNG được ghi OFFLINE đè lên phiên mới
      awaitStatus(u, "ONLINE");
      assertEquals(PacketType.PONG, second.call(PacketType.PING, Map.of()).type());
      assertTrue(server.activeSessions().containsKey(second.userId), "phiên mới vẫn nằm trong registry");
    }
    awaitStatus(u, "OFFLINE");
  }

  @Test
  void plainTcpIsRejected() throws Exception {
    try (Socket plain = new Socket("localhost", server.getPort())) {
      plain.setSoTimeout(5_000);
      OutputStream out = plain.getOutputStream();
      out.write((Packet.of("x", PacketType.PING, Map.of()).toJson() + "\n").getBytes(StandardCharsets.UTF_8));
      out.flush();
      InputStream in = plain.getInputStream();
      StringBuilder got = new StringBuilder();
      try {
        for (int b; (b = in.read()) != -1; ) got.append((char) b);
      } catch (java.io.IOException closedOrReset) {
        // server cắt kết nối — đúng mong đợi
      }
      assertFalse(got.toString().contains("PONG"), "plain TCP không được nhận phản hồi nghiệp vụ");
    }
  }

  @Test
  void clientWithoutServerCertInTruststoreRejectsHandshake() throws Exception {
    SSLContext defaults = SSLContext.getDefault(); // truststore mặc định của JVM, không có chứng chỉ tự ký
    try (SSLSocket s = (SSLSocket) defaults.getSocketFactory().createSocket("localhost", server.getPort())) {
      assertThrows(SSLHandshakeException.class, s::startHandshake);
    }
  }

  @Test
  void unauthenticatedPacketsRejectedThenDisconnected() throws Exception {
    try (TestClient c = new TestClient(server.getPort())) {
      for (int i = 1; i <= 4; i++) {
        Packet r = c.call(PacketType.P2P_MSG_SEND, Map.of("receiverId", 1, "msgType", "TEXT", "content", "hi"));
        assertEquals(PacketType.ERROR, r.type());
        assertEquals(ErrorCode.ERR_AUTH_001.name(), code(r));
      }
      assertNull(c.read(), "vi phạm lần 4 (> 3) phải bị ngắt kết nối");
    }
  }

  @Test
  void malformedJsonGetsErrChat002AndConnectionSurvives() throws Exception {
    try (TestClient c = new TestClient(server.getPort())) {
      c.socket.getOutputStream().write("{not json\n".getBytes(StandardCharsets.UTF_8));
      c.socket.getOutputStream().flush();
      Packet err = c.read();
      assertEquals(ErrorCode.ERR_CHAT_002.name(), code(err));
      assertEquals(PacketType.PONG, c.call(PacketType.PING, Map.of()).type());
    }
  }

  @Test
  void lockedAfterMoreThanFiveWrongPasswords() throws Exception {
    String u = registerAndVerify(newUsername());
    try (TestClient c = new TestClient(server.getPort())) {
      Map<String, String> bad = Map.of("username", u, "password", "sai-mat-khau");
      for (int i = 1; i <= 5; i++) {
        assertEquals(ErrorCode.ERR_AUTH_002.name(), code(c.call(PacketType.LOGIN_REQUEST, bad)), "lần sai " + i);
      }
      assertEquals(ErrorCode.ERR_AUTH_003.name(), code(c.call(PacketType.LOGIN_REQUEST, bad)), "lần sai thứ 6 → khóa");
      assertEquals(ErrorCode.ERR_AUTH_003.name(), code(c.call(PacketType.LOGIN_REQUEST, Map.of("username", u, "password", PASSWORD))),
          "đang khóa thì mật khẩu đúng cũng bị từ chối");
    }
  }

  @Test
  void otpAllowsOnlyThreeWrongAttempts() throws Exception {
    String u = newUsername();
    try (TestClient c = new TestClient(server.getPort())) {
      c.call(PacketType.REGISTER_REQUEST, registerBody(u));
      String otp = smtp.awaitOtp();
      String wrong = otp.equals("000000") ? "000001" : "000000";
      for (int i = 0; i < 3; i++) {
        assertEquals(ErrorCode.ERR_AUTH_004.name(), code(c.call(PacketType.VERIFY_OTP_REQUEST, Map.of("email", u + "@zalochat.test", "otp", wrong))));
      }
      assertEquals(ErrorCode.ERR_AUTH_004.name(), code(c.call(PacketType.VERIFY_OTP_REQUEST, Map.of("email", u + "@zalochat.test", "otp", otp))),
          "sau 3 lần sai, OTP đúng cũng bị vô hiệu");
      // đăng ký lại cùng tài khoản chưa xác thực → OTP mới dùng được
      assertEquals(PacketType.REGISTER_PENDING_OTP, c.call(PacketType.REGISTER_REQUEST, registerBody(u)).type());
      assertEquals(PacketType.VERIFY_OTP_OK, c.call(PacketType.VERIFY_OTP_REQUEST, Map.of("email", u + "@zalochat.test", "otp", smtp.awaitOtp())).type());
    }
  }

  @Test
  void duplicateAndInvalidRegistrationRejected() throws Exception {
    String u = registerAndVerify(newUsername());
    try (TestClient c = new TestClient(server.getPort())) {
      assertEquals(ErrorCode.ERR_AUTH_005.name(), code(c.call(PacketType.REGISTER_REQUEST, registerBody(u))));
      assertEquals(ErrorCode.ERR_CHAT_002.name(), code(c.call(PacketType.REGISTER_REQUEST,
          Map.of("username", "ab", "email", "x@zalochat.test", "displayName", "X", "password", PASSWORD))));
      assertEquals(ErrorCode.ERR_CHAT_002.name(), code(c.call(PacketType.REGISTER_REQUEST,
          Map.of("username", newUsername(), "email", "khong-phai-email", "displayName", "X", "password", PASSWORD))));
      assertEquals(ErrorCode.ERR_CHAT_002.name(), code(c.call(PacketType.REGISTER_REQUEST,
          Map.of("username", newUsername(), "email", "y@zalochat.test", "displayName", "X", "password", "short"))));
    }
  }

  @Test
  void mailFailureRollsBackAndPushesErrMail001() throws Exception {
    smtp.rejectAuth = true;
    String u = newUsername();
    try (TestClient c = new TestClient(server.getPort())) {
      String id = c.send(PacketType.REGISTER_REQUEST, registerBody(u));
      Packet pending = c.read();
      assertEquals(PacketType.REGISTER_PENDING_OTP, pending.type());
      Packet err = c.read();
      assertEquals(id, err.requestId());
      assertEquals(ErrorCode.ERR_MAIL_001.name(), code(err));
      assertNull(one("SELECT username FROM users WHERE username = ?", u), "user chưa xác thực phải bị rollback");
      assertNull(one("SELECT otp_id FROM otp_codes WHERE email = ?", u + "@zalochat.test"), "OTP phải bị rollback");
    }
  }
}
