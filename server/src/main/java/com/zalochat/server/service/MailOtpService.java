package com.zalochat.server.service;

import com.zalochat.server.config.ServerConfig;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gửi OTP qua SMTP thuần socket: 587 (STARTTLS, EHLO lại sau khi nâng cấp TLS) hoặc 465 (SMTPS, TLS ngay từ đầu) + AUTH LOGIN (Base64).
 * Cả hai chế độ đều kiểm tra hostname của chứng chỉ theo {@code SMTP_HOST}.
 * Retry tối đa 4 lần (exponential backoff) khi 4xx / timeout / lỗi mạng; gặp 5xx hoặc lỗi TLS thì dừng ngay.
 */
public final class MailOtpService implements AutoCloseable {

  public static final int MAX_ATTEMPTS = 4;
  private static final long MAX_DELAY_MS = 60_000;
  /** Subject tiếng Việt theo RFC 2047 (encoded-word UTF-8/Base64, < 75 ký tự). */
  static final String SUBJECT = "=?UTF-8?B?" + b64("Mã xác thực ZaloChat của bạn") + "?=";
  private static final Logger log = LoggerFactory.getLogger(MailOtpService.class);

  public static final class MailException extends Exception {
    MailException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private static final class TransientSmtpException extends IOException {
    TransientSmtpException(String m) {
      super(m);
    }
  }

  private static final class PermanentSmtpException extends IOException {
    PermanentSmtpException(String m) {
      super(m);
    }
  }

  private final String host;
  private final int port;
  private final String user;
  private final String password;
  private final String from;
  private final SSLSocketFactory ssf;
  private final boolean smtps; // true = TLS ngay khi kết nối (cổng 465); false = STARTTLS (cổng 587)
  private final long baseDelayMs;
  private final boolean devLog;
  private final ExecutorService executor =
      Executors.newFixedThreadPool(
          4,
          r -> {
            Thread t = new Thread(r, "mail-otp");
            t.setDaemon(true);
            return t;
          });

  public MailOtpService(
      String host, int port, String user, String password, String from, SSLSocketFactory ssf, long baseDelayMs, boolean devLog) {
    this(host, port, user, password, from, ssf, baseDelayMs, devLog, port == 465);
  }

  /** {@code smtps} cho phép test chạy SMTPS trên cổng ngẫu nhiên của SMTP giả. */
  public MailOtpService(
      String host, int port, String user, String password, String from, SSLSocketFactory ssf, long baseDelayMs, boolean devLog,
      boolean smtps) {
    this.smtps = smtps;
    this.host = host;
    this.port = port;
    this.user = user;
    this.password = password;
    this.from = from != null && !from.isBlank() ? from : user;
    this.ssf = ssf;
    this.baseDelayMs = baseDelayMs;
    this.devLog = devLog;
  }

  public static MailOtpService from(ServerConfig c) {
    return new MailOtpService(
        c.smtpHost(), c.smtpPort(), c.smtpUser(), c.smtpPassword(), c.smtpFrom(),
        (SSLSocketFactory) SSLSocketFactory.getDefault(), 2000, c.mailDevLog());
  }

  /** Hoàn tất exceptionally với {@link MailException} (trong CompletionException) nếu thất bại sau retry. */
  public CompletableFuture<Void> sendOtpAsync(String to, String otp) {
    return CompletableFuture.runAsync(
        () -> {
          try {
            sendOtp(to, otp);
          } catch (MailException e) {
            throw new CompletionException(e);
          }
        },
        executor);
  }

  /** Gửi đồng bộ kèm retry. */
  public void sendOtp(String to, String otp) throws MailException {
    if (host == null || host.isBlank()) {
      if (devLog) {
        // DEV ONLY (MAIL_DEV_LOG=true): cố ý chỉ in ra console, không qua logger/file.
        System.out.println("[DEV ONLY - MAIL_DEV_LOG=true] OTP cho " + to + ": " + otp);
        return;
      }
      throw new MailException("SMTP chưa được cấu hình (SMTP_HOST)", null);
    }
    if (from == null || from.isBlank()) throw new MailException("Thiếu SMTP_FROM / SMTP_USER", null);
    String html = buildHtml(otp);
    IOException last = null;
    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      try {
        deliver(to, html);
        return;
      } catch (PermanentSmtpException | SSLException e) {
        throw new MailException("SMTP từ chối: " + e.getMessage(), e);
      } catch (IOException e) { // Transient 4xx, SocketTimeoutException, lỗi kết nối
        last = e;
        log.warn("SMTP attempt {}/{} failed: {}", attempt, MAX_ATTEMPTS, e.getMessage());
        if (attempt < MAX_ATTEMPTS) {
          try {
            Thread.sleep(backoffMs(baseDelayMs, attempt));
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new MailException("Bị ngắt khi chờ retry", ie);
          }
        }
      }
    }
    throw new MailException("SMTP thất bại sau " + MAX_ATTEMPTS + " lần thử", last);
  }

  static long backoffMs(long base, int attempt) {
    return Math.min(base * (1L << (attempt - 1)), MAX_DELAY_MS);
  }

  private void deliver(String to, String html) throws IOException {
    Socket sock = new Socket();
    try {
      sock.connect(new InetSocketAddress(host, port), 10_000);
      sock.setSoTimeout(15_000);
      if (smtps) sock = tls(sock);
      Channel ch = new Channel(sock);
      ch.expect(220);
      ch.send("EHLO localhost");
      ch.expect(250);
      if (!smtps) {
        ch.send("STARTTLS");
        ch.expect(220);
        sock = tls(sock);
        ch = new Channel(sock);
        ch.send("EHLO localhost");
        ch.expect(250);
      }
      if (user != null && !user.isBlank()) {
        ch.send("AUTH LOGIN");
        ch.expect(334);
        ch.send(b64(user));
        ch.expect(334);
        ch.send(b64(password == null ? "" : password));
        ch.expect(235);
      }
      ch.send("MAIL FROM:<" + from + ">");
      ch.expect(250);
      ch.send("RCPT TO:<" + to + ">");
      ch.expect(250, 251);
      ch.send("DATA");
      ch.expect(354);
      ch.raw(dotStuff(message(to, html)) + ".\r\n");
      ch.expect(250);
      try {
        ch.send("QUIT");
      } catch (IOException ignored) {
        // thư đã được nhận (250); lỗi khi QUIT không đáng kể
        log.debug("QUIT failed after successful delivery");
      }
    } finally {
      try {
        sock.close();
      } catch (IOException e) {
        log.debug("close smtp socket: {}", e.getMessage());
      }
    }
  }

  private Socket tls(Socket plain) throws IOException {
    SSLSocket s = (SSLSocket) ssf.createSocket(plain, host, port, true);
    SSLParameters p = s.getSSLParameters();
    p.setEndpointIdentificationAlgorithm("HTTPS"); // kiểm tra hostname của chứng chỉ SMTP
    p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
    s.setSSLParameters(p);
    s.startHandshake();
    return s;
  }

  private String message(String to, String html) {
    String body = Base64.getMimeEncoder().encodeToString(html.getBytes(StandardCharsets.UTF_8));
    return "From: ZaloChat <" + from + ">\r\n"
        + "To: <" + to + ">\r\n"
        + "Subject: " + SUBJECT + "\r\n"
        + "Date: " + DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC)) + "\r\n"
        + "Message-ID: <" + UUID.randomUUID() + "@zalochat>\r\n"
        + "MIME-Version: 1.0\r\n"
        + "Content-Type: text/html; charset=UTF-8\r\n"
        + "Content-Transfer-Encoding: base64\r\n\r\n"
        + body + "\r\n";
  }

  /** RFC 5321 §4.5.2: dòng DATA bắt đầu bằng '.' phải được nhân đôi để không bị hiểu là kết thúc thư. */
  public static String dotStuff(String data) {
    return ("\n" + data).replace("\n.", "\n..").substring(1);
  }

  private static String buildHtml(String otp) {
    return "<!DOCTYPE html><html><head><meta charset=\"UTF-8\"></head><body><div style=\"font-family:Arial,sans-serif;max-width:480px;margin:auto\">"
        + "<h2 style=\"color:#0068FF\">ZaloChat</h2>"
        + "<p>Mã xác thực (OTP) của bạn là:</p>"
        + "<p style=\"font-size:32px;letter-spacing:6px;margin:16px 0\"><b>" + otp + "</b></p>"
        + "<p>Mã có hiệu lực trong 5 phút. Không chia sẻ mã này với bất kỳ ai.</p></div></body></html>";
  }

  private static String b64(String s) {
    return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }

  /** Một kết nối SMTP: gửi lệnh, đọc phản hồi (gồm cả multiline "250-..."). */
  private static final class Channel {
    private final BufferedReader in;
    private final OutputStream out;

    Channel(Socket s) throws IOException {
      this.in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
      this.out = s.getOutputStream();
    }

    void send(String line) throws IOException {
      raw(line + "\r\n");
    }

    void raw(String s) throws IOException {
      out.write(s.getBytes(StandardCharsets.UTF_8));
      out.flush();
    }

    void expect(int... ok) throws IOException {
      String line;
      do {
        line = in.readLine();
        if (line == null) throw new IOException("SMTP connection closed");
      } while (line.length() >= 4 && line.charAt(3) == '-');
      int code;
      try {
        code = Integer.parseInt(line.substring(0, 3));
      } catch (RuntimeException e) {
        throw new PermanentSmtpException("Malformed SMTP reply");
      }
      for (int c : ok) if (c == code) return;
      if (code / 100 == 4) throw new TransientSmtpException("SMTP " + line);
      throw new PermanentSmtpException("SMTP " + line);
    }
  }
}
