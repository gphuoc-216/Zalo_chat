package com.zalochat.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zalochat.server.config.ServerConfig;
import com.zalochat.server.config.SslContextFactory;
import com.zalochat.server.service.MailOtpService;
import com.zalochat.server.service.MailOtpService.MailException;
import java.nio.file.Files;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Kiểm chứng giao thức SMTP (STARTTLS + AUTH LOGIN + retry) bằng SMTP giả — không cần Gmail thật. */
class MailOtpServiceTest {
  static MockSmtpServer smtp;
  static MailOtpService mail;

  @BeforeAll
  static void setUp() throws Exception {
    ServerConfig cfg = ServerConfig.load();
    assumeTrue(System.getenv("CHAT_CERT_PASSWORD") != null, "SKIP: chưa đặt CHAT_CERT_PASSWORD");
    assumeTrue(Files.exists(cfg.certPath()) && Files.exists(TestTls.CLIENT_CRT), "SKIP: chưa chạy scripts/gen-certs");
    smtp = new MockSmtpServer(SslContextFactory.create(cfg));
    mail = new MailOtpService("localhost", smtp.port(), MockSmtpServer.USER, MockSmtpServer.PASS, "noreply@zalochat.test",
        TestTls.clientContext().getSocketFactory(), 5, false);
  }

  @AfterAll
  static void tearDown() throws Exception {
    if (mail != null) mail.close();
    if (smtp != null) smtp.close();
  }

  @BeforeEach
  void reset() {
    smtp.reset();
  }

  @Test
  void deliversOtpOverStarttlsWithAuthLogin() throws Exception {
    mail.sendOtp("an@zalochat.test", "123456");
    assertEquals(1, smtp.sessions.get());
    assertEquals("123456", smtp.awaitOtp());
  }

  @Test
  void retriesOn4xxThenSucceeds() throws Exception {
    smtp.transientFailures = 2;
    mail.sendOtp("an@zalochat.test", "654321");
    assertEquals(3, smtp.sessions.get(), "2 lần 451 rồi thành công ở lần 3");
    assertEquals("654321", smtp.awaitOtp());
  }

  @Test
  void givesUpAfterFourAttemptsOn4xx() {
    smtp.transientFailures = 99;
    assertThrows(MailException.class, () -> mail.sendOtp("an@zalochat.test", "111111"));
    assertEquals(MailOtpService.MAX_ATTEMPTS, smtp.sessions.get());
    assertTrue(smtp.htmlBodies.isEmpty());
  }

  @Test
  void stopsImmediatelyOn5xx() {
    smtp.rejectAuth = true; // 535
    assertThrows(MailException.class, () -> mail.sendOtp("an@zalochat.test", "222222"));
    assertEquals(1, smtp.sessions.get(), "5xx không được retry");
  }

  @Test
  void deliversOtpOverSmtpsImplicitTls() throws Exception { // kiểu cổng 465: TLS ngay khi kết nối, không STARTTLS
    try (MockSmtpServer smtps = new MockSmtpServer(SslContextFactory.create(ServerConfig.load()), true);
        MailOtpService svc = new MailOtpService("localhost", smtps.port(), MockSmtpServer.USER, MockSmtpServer.PASS, "noreply@zalochat.test",
            TestTls.clientContext().getSocketFactory(), 5, false, true)) {
      svc.sendOtp("an@zalochat.test", "246810");
      assertEquals(1, smtps.sessions.get());
      assertEquals("246810", smtps.awaitOtp());
    }
  }

  @Test
  void subjectIsRfc2047Utf8AndBodyIsUtf8Html() throws Exception {
    mail.sendOtp("an@zalochat.test", "135790");
    String html = smtp.htmlBodies.poll(10, java.util.concurrent.TimeUnit.SECONDS);
    String headers = smtp.rawHeaders.poll(10, java.util.concurrent.TimeUnit.SECONDS);
    assertNotNull(headers);
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^Subject: =\\?UTF-8\\?B\\?([A-Za-z0-9+/=]+)\\?=$").matcher(headers);
    assertTrue(m.find(), () -> "Subject phải là encoded-word RFC 2047:\n" + headers);
    assertEquals("Mã xác thực ZaloChat của bạn", new String(java.util.Base64.getDecoder().decode(m.group(1)), java.nio.charset.StandardCharsets.UTF_8));
    assertTrue(headers.chars().allMatch(c -> c < 128), "header phải thuần ASCII");
    assertTrue(headers.contains("Content-Type: text/html; charset=UTF-8"));
    assertNotNull(html);
    assertTrue(html.contains("Mã xác thực (OTP)") && html.contains("<b>135790</b>"), "thân thư UTF-8 giữ nguyên dấu tiếng Việt");
  }

  @Test
  void dotStuffingDoublesLeadingDots() {
    assertEquals("a\r\n..b\r\n...\r\nc.d\r\n", MailOtpService.dotStuff("a\r\n.b\r\n..\r\nc.d\r\n"));
    assertEquals("..first\r\n", MailOtpService.dotStuff(".first\r\n"));
  }

  @Test
  void failsWithoutHostUnlessDevLog() {
    var unconfigured = new MailOtpService(null, 587, null, null, null, null, 5, false);
    assertThrows(MailException.class, () -> unconfigured.sendOtp("an@zalochat.test", "333333"));
    unconfigured.close();
  }
}
