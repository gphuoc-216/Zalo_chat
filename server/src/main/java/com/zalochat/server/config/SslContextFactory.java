package com.zalochat.server.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Nạp server.p12 thành SSLContext; chỉ cho phép TLS 1.2 / 1.3. */
public final class SslContextFactory {

  public static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

  private SslContextFactory() {}

  public static SSLContext create(ServerConfig cfg) throws IOException, GeneralSecurityException {
    return create(cfg.certPath(), cfg.certPassword());
  }

  public static SSLContext create(Path p12, char[] password) throws IOException, GeneralSecurityException {
    KeyStore ks = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(p12)) {
      ks.load(in, password);
    }
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    kmf.init(ks, password);
    Arrays.fill(password, '\0');
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(kmf.getKeyManagers(), null, null);
    return ctx;
  }

  /** Tạo SSLServerSocket đã khóa giao thức TLS 1.2/1.3 (dùng cho Port 5000 và 5001). */
  public static SSLServerSocket newServerSocket(SSLContext ctx, int port) throws IOException {
    SSLServerSocket s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(port);
    s.setEnabledProtocols(PROTOCOLS);
    return s;
  }
}
