package com.zalochat.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/** SMTP giả cho test: STARTTLS thật (hoặc SMTPS "implicit TLS" kiểu cổng 465) + AUTH LOGIN (user "mailuser" / pass "mailpass"). */
final class MockSmtpServer implements AutoCloseable {
  static final String USER = "mailuser";
  static final String PASS = "mailpass";

  final AtomicInteger sessions = new AtomicInteger();
  /** Số kết nối đầu tiên bị trả 451 (lỗi tạm) ở bước MAIL FROM. */
  volatile int transientFailures;
  /** true → AUTH luôn trả 535 (lỗi vĩnh viễn). */
  volatile boolean rejectAuth;
  final BlockingQueue<String> htmlBodies = new LinkedBlockingQueue<>();
  /** Phần header thô của từng thư nhận được (để kiểm tra Subject RFC 2047...). */
  final BlockingQueue<String> rawHeaders = new LinkedBlockingQueue<>();
  private final boolean implicitTls;

  private final ServerSocket server;
  private final SSLContext tls;

  MockSmtpServer(SSLContext tls) throws IOException {
    this(tls, false);
  }

  MockSmtpServer(SSLContext tls, boolean implicitTls) throws IOException {
    this.implicitTls = implicitTls;
    this.tls = tls;
    this.server = new ServerSocket(0);
    Thread t = new Thread(this::acceptLoop, "mock-smtp");
    t.setDaemon(true);
    t.start();
  }

  int port() {
    return server.getLocalPort();
  }

  void reset() {
    sessions.set(0);
    transientFailures = 0;
    rejectAuth = false;
    htmlBodies.clear();
    rawHeaders.clear();
  }

  /** Lấy mã OTP 6 số từ email mới nhất (chờ tối đa 10 giây). */
  String awaitOtp() throws InterruptedException {
    String html = htmlBodies.poll(10, TimeUnit.SECONDS);
    if (html == null) throw new AssertionError("Không nhận được email OTP");
    Matcher m = Pattern.compile("<b>(\\d{6})</b>").matcher(html);
    if (!m.find()) throw new AssertionError("Email không chứa OTP");
    return m.group(1);
  }

  private void acceptLoop() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        int index = sessions.incrementAndGet();
        Thread t = new Thread(() -> serve(s, index), "mock-smtp-session");
        t.setDaemon(true);
        t.start();
      } catch (IOException e) {
        return;
      }
    }
  }

  private void serve(Socket sock, int index) {
    try (Socket ignored = sock) {
      Socket s = sock;
      boolean secure = implicitTls;
      if (implicitTls) {
        SSLSocket ssl = (SSLSocket) tls.getSocketFactory().createSocket(s, null, s.getPort(), true);
        ssl.setUseClientMode(false);
        ssl.startHandshake();
        s = ssl;
      }
      BufferedReader in = reader(s);
      OutputStream out = s.getOutputStream();
      reply(out, "220 mock ESMTP");
      String line;
      while ((line = in.readLine()) != null) {
        String cmd = line.toUpperCase();
        if (cmd.startsWith("EHLO")) {
          reply(out, secure ? "250-mock\r\n250 AUTH LOGIN" : "250-mock\r\n250-STARTTLS\r\n250 AUTH LOGIN");
        } else if (cmd.startsWith("STARTTLS")) {
          reply(out, "220 go ahead");
          SSLSocket ssl = (SSLSocket) tls.getSocketFactory().createSocket(s, null, s.getPort(), true);
          ssl.setUseClientMode(false);
          ssl.startHandshake();
          s = ssl;
          in = reader(s);
          out = s.getOutputStream();
          secure = true;
        } else if (cmd.startsWith("AUTH LOGIN")) {
          reply(out, "334 VXNlcm5hbWU6");
          String u = decode(in.readLine());
          reply(out, "334 UGFzc3dvcmQ6");
          String p = decode(in.readLine());
          reply(out, !rejectAuth && USER.equals(u) && PASS.equals(p) ? "235 ok" : "535 authentication failed");
        } else if (cmd.startsWith("MAIL FROM")) {
          if (!secure) reply(out, "530 Must issue STARTTLS first");
          else if (index <= transientFailures) reply(out, "451 try again later");
          else reply(out, "250 ok");
        } else if (cmd.startsWith("RCPT TO")) {
          reply(out, "250 ok");
        } else if (cmd.startsWith("DATA")) {
          reply(out, "354 go");
          StringBuilder msg = new StringBuilder();
          while ((line = in.readLine()) != null && !line.equals(".")) {
            msg.append(line.startsWith("..") ? line.substring(1) : line).append("\r\n"); // bỏ dot-stuffing
          }
          String all = msg.toString();
          rawHeaders.add(all.substring(0, all.indexOf("\r\n\r\n")));
          String b64 = all.substring(all.indexOf("\r\n\r\n") + 4);
          htmlBodies.add(new String(Base64.getMimeDecoder().decode(b64), StandardCharsets.UTF_8));
          reply(out, "250 queued");
        } else if (cmd.startsWith("QUIT")) {
          reply(out, "221 bye");
          return;
        } else {
          reply(out, "502 unsupported");
        }
      }
    } catch (IOException e) {
      // client ngắt giữa chừng — bình thường trong test retry
    }
  }

  private static BufferedReader reader(Socket s) throws IOException {
    return new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
  }

  private static String decode(String b64) {
    return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
  }

  private static void reply(OutputStream out, String text) throws IOException {
    out.write((text + "\r\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
