package com.zalochat.server.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;

/**
 * M1 smoke test cần môi trường thật: MySQL (đã chạy schema.sql) + chứng chỉ (đã chạy scripts/gen-certs).
 * Thiếu biến môi trường / file thì test bị SKIP (không phải PASS) — xem log của surefire.
 */
class InfraSmokeTest {

  private static final Path CLIENT_CRT = Path.of("client/certs/server.crt");

  @Test
  void dbPoolStoresAndReadsEmojiAsUtf8mb4() throws Exception {
    assumeTrue(System.getenv("DB_PASSWORD") != null, "SKIP: chưa đặt DB_PASSWORD");
    String text = "Test 😂🔥";
    try (DbPool pool = new DbPool(ServerConfig.load());
        Connection c = pool.getConnection()) {
      try (Statement st = c.createStatement()) {
        st.execute("CREATE TEMPORARY TABLE emoji_check (id INT PRIMARY KEY, t VARCHAR(50)) CHARACTER SET utf8mb4");
      }
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO emoji_check VALUES (1, ?)")) {
        ps.setString(1, text);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = c.prepareStatement("SELECT t FROM emoji_check WHERE id = 1");
          ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next());
        assertEquals(text, rs.getString(1));
      }
    }
  }

  @Test
  void serverContextLoadsAndClientTruststoreHandshakesOnTls12or13() throws Exception {
    ServerConfig cfg = ServerConfig.load();
    assumeTrue(System.getenv("CHAT_CERT_PASSWORD") != null, "SKIP: chưa đặt CHAT_CERT_PASSWORD");
    assumeTrue(Files.exists(cfg.certPath()) && Files.exists(CLIENT_CRT), "SKIP: chưa chạy scripts/gen-certs");

    SSLContext serverCtx = SslContextFactory.create(cfg);

    // Client: TrustStore chỉ chứa server.crt (không TrustAll), kiểm tra hostname "localhost".
    KeyStore ts = KeyStore.getInstance(KeyStore.getDefaultType());
    ts.load(null, null);
    try (InputStream in = Files.newInputStream(CLIENT_CRT)) {
      Certificate crt = CertificateFactory.getInstance("X.509").generateCertificate(in);
      ts.setCertificateEntry("zalochat", crt);
    }
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tmf.init(ts);
    SSLContext clientCtx = SSLContext.getInstance("TLS");
    clientCtx.init(null, tmf.getTrustManagers(), null);

    try (SSLServerSocket server = SslContextFactory.newServerSocket(serverCtx, 0)) {
      CompletableFuture<Void> accepted = CompletableFuture.runAsync(() -> {
        try (SSLSocket s = (SSLSocket) server.accept()) {
          s.startHandshake();
          s.getOutputStream().write(1);
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      });
      try (SSLSocket client = (SSLSocket) clientCtx.getSocketFactory().createSocket("localhost", server.getLocalPort())) {
        SSLParameters p = client.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        client.setSSLParameters(p);
        client.startHandshake();
        String proto = client.getSession().getProtocol();
        assertTrue(proto.equals("TLSv1.2") || proto.equals("TLSv1.3"), proto);
        assertEquals(1, client.getInputStream().read());
      }
      accepted.get();
    }
  }
}
