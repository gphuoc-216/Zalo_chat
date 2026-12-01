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

  // [ÔN TẬP] Chỉ cho phép TLS 1.3 và 1.2 (tắt SSLv3/TLS1.0/1.1 vì có lỗ hổng)
  public static final String[] PROTOCOLS = {"TLSv1.3", "TLSv1.2"};

  private SslContextFactory() {}

  public static SSLContext create(ServerConfig cfg) throws IOException, GeneralSecurityException {
    return create(cfg.certPath(), cfg.certPassword());
  }

  public static SSLContext create(Path p12, char[] password) throws IOException, GeneralSecurityException {
    // [ÔN TẬP] Tạo "kho khóa" PKCS12 chứa private key + chứng chỉ của Server
    KeyStore ks = KeyStore.getInstance("PKCS12");
    // [ÔN TẬP] Mở file server.p12; try-with-resources tự đóng file kể cả khi lỗi
    try (InputStream in = Files.newInputStream(p12)) {
      // [ÔN TẬP] Nạp file vào kho, cần mật khẩu CHAT_CERT_PASSWORD
      ks.load(in, password);
    }
    // [ÔN TẬP] KeyManager = bộ phận "trình" private key khi client bắt tay TLS
    KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    // [ÔN TẬP] Gắn kho khóa vào KeyManager
    kmf.init(ks, password);
    // [ÔN TẬP] Xóa mật khẩu khỏi RAM ngay sau khi dùng
    Arrays.fill(password, '\0');
    // [ÔN TẬP] SSLContext = bộ cấu hình TLS dùng để tạo socket mã hóa
    SSLContext ctx = SSLContext.getInstance("TLS");
    // [ÔN TẬP] Server chỉ cần KeyManager (chứng minh mình là ai), không kiểm cert của client
    ctx.init(kmf.getKeyManagers(), null, null);
    return ctx;
  }

  /** Tạo SSLServerSocket đã khóa giao thức TLS 1.2/1.3 (dùng cho Port 5000 và 5001). */
  public static SSLServerSocket newServerSocket(SSLContext ctx, int port) throws IOException {
    // [ÔN TẬP] Mở cổng lắng nghe đã bọc TLS (dùng cho cả Port 5000 và 5001)
    SSLServerSocket s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(port);
    // [ÔN TẬP] Khóa chỉ TLS 1.2/1.3
    s.setEnabledProtocols(PROTOCOLS);
    return s;
  }
}
