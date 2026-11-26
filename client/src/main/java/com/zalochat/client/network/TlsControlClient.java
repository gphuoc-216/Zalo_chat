package com.zalochat.client.network;

import com.zalochat.shared.protocol.NdjsonReader;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * Kết nối TLS tới Port 5000. Chỉ tin cậy đúng chứng chỉ server.crt (kiểm tra chuỗi, thời hạn, hostname/SAN) — KHÔNG TrustAll.
 * 1 luồng đọc nền + 1 luồng gửi; mọi hàm công khai không chặn (an toàn khi gọi từ nơi cần tránh blocking I/O).
 */
public final class TlsControlClient implements AutoCloseable {

  public interface Listener {
    /** Gói không khớp request nào (FORCE_LOGOUT, hoặc ERROR đến muộn). Gọi trên luồng đọc nền. */
    void onPush(TlsControlClient source, Packet p);

    /** Kết nối đã đóng (do server, lỗi mạng hoặc close()). Gọi đúng 1 lần. */
    void onDisconnected(TlsControlClient source);
  }

  private static final long REQUEST_TIMEOUT_SEC = 20;
  /** PING mỗi 15 s; không có PONG sau 20 s (REQUEST_TIMEOUT_SEC) thì coi như mất kết nối và đóng socket. */
  private static final long HEARTBEAT_INTERVAL_SEC = 15;

  private final SSLSocket socket;
  private final NdjsonReader reader;
  private final OutputStream out;
  private final Listener listener;
  private final ReentrantLock sendLock = new ReentrantLock();
  private final ConcurrentHashMap<String, CompletableFuture<Packet>> pending = new ConcurrentHashMap<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private volatile ScheduledExecutorService heartbeat;
  private final ExecutorService sender =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "tls-control-send");
            t.setDaemon(true);
            return t;
          });

  private TlsControlClient(SSLSocket socket, Listener listener) throws IOException {
    this.socket = socket;
    this.listener = listener;
    this.reader = new NdjsonReader(socket.getInputStream());
    this.out = new BufferedOutputStream(socket.getOutputStream());
    Thread t = new Thread(this::readLoop, "tls-control-read");
    t.setDaemon(true);
    t.start();
  }

  /** Blocking — gọi từ luồng nền. */
  public static TlsControlClient connect(String host, int port, Path trustedCert, Listener listener) throws IOException {
    SSLContext ctx = trustOnly(trustedCert);
    Socket plain = new Socket();
    try {
      plain.connect(new InetSocketAddress(host, port), 10_000);
      SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true);
      SSLParameters p = s.getSSLParameters();
      p.setEndpointIdentificationAlgorithm("HTTPS"); // CN/SAN phải khớp host
      p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
      s.setSSLParameters(p);
      s.setSoTimeout(10_000);
      s.startHandshake();
      s.setSoTimeout(0);
      return new TlsControlClient(s, listener);
    } catch (IOException | RuntimeException e) {
      try {
        plain.close();
      } catch (IOException ignored) {
        // đã lỗi sẵn, chỉ dọn tài nguyên
      }
      throw e;
    }
  }

  static SSLContext trustOnly(Path crt) throws IOException {
    try (InputStream in = Files.newInputStream(crt)) {
      Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(in);
      KeyStore ts = KeyStore.getInstance(KeyStore.getDefaultType());
      ts.load(null, null);
      ts.setCertificateEntry("zalochat-server", cert);
      TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      tmf.init(ts);
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(null, tmf.getTrustManagers(), null);
      return ctx;
    } catch (GeneralSecurityException e) {
      throw new IOException("Không nạp được chứng chỉ " + crt, e);
    }
  }

  /** Bắt đầu gửi PING định kỳ; onServerTime nhận serverTimeMs của mỗi PONG (gọi trên luồng nền). */
  public void startHeartbeat(Consumer<Long> onServerTime) {
    if (closed.get()) return;
    ScheduledExecutorService hb =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "tls-heartbeat");
              t.setDaemon(true);
              return t;
            });
    heartbeat = hb;
    hb.scheduleWithFixedDelay(
        () ->
            request(PacketType.PING, Map.of())
                .whenComplete(
                    (pong, err) -> {
                      if (err != null) close(); // quá 20 s không có PONG, hoặc ghi lỗi
                      else if (pong.type() == PacketType.PONG) onServerTime.accept(pong.payload().path("serverTimeMs").asLong());
                    }),
        HEARTBEAT_INTERVAL_SEC, HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS);
  }

  public boolean isOpen() {
    return !closed.get();
  }

  /** Gửi request và nhận phản hồi cùng requestId (có thể là gói ERROR). */
  public CompletableFuture<Packet> request(PacketType type, Object payload) {
    String id = UUID.randomUUID().toString();
    CompletableFuture<Packet> f = new CompletableFuture<Packet>().orTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS);
    pending.put(id, f);
    f.whenComplete((r, e) -> pending.remove(id));
    write(Packet.of(id, type, payload))
        .exceptionally(
            e -> {
              f.completeExceptionally(e);
              close();
              return null;
            });
    return f;
  }

  /** Gửi gói không chờ phản hồi (vd. LOGOUT_REQUEST). Hoàn tất khi đã ghi xong. */
  public CompletableFuture<Void> send(PacketType type, Object payload) {
    return write(Packet.of(UUID.randomUUID().toString(), type, payload));
  }

  private CompletableFuture<Void> write(Packet p) {
    if (closed.get()) return CompletableFuture.failedFuture(new IOException("Connection closed"));
    byte[] data = (p.toJson() + "\n").getBytes(StandardCharsets.UTF_8);
    return CompletableFuture.runAsync(
        () -> {
          sendLock.lock();
          try {
            out.write(data);
            out.flush();
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          } finally {
            sendLock.unlock();
          }
        },
        sender);
  }

  private void readLoop() {
    try {
      String line;
      while ((line = readSafely()) != null) {
        if (line.isEmpty()) continue;
        Packet p;
        try {
          p = Packet.parse(line);
        } catch (IllegalArgumentException e) {
          continue; // bỏ qua gói hỏng
        }
        CompletableFuture<Packet> f = p.requestId() == null ? null : pending.remove(p.requestId());
        if (f != null) f.complete(p);
        else listener.onPush(this, p);
      }
    } catch (IOException e) {
      // mất kết nối: dọn ở finally
    } finally {
      close();
    }
  }

  private String readSafely() throws IOException {
    while (true) {
      try {
        return reader.readLine();
      } catch (NdjsonReader.FrameTooLargeException e) {
        // server không bao giờ gửi >64 KB; bỏ qua dòng này
      }
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    try {
      socket.close();
    } catch (IOException ignored) {
      // đang đóng
    }
    sender.shutdownNow();
    ScheduledExecutorService hb = heartbeat;
    if (hb != null) hb.shutdownNow();
    pending.values().forEach(f -> f.completeExceptionally(new IOException("Connection closed")));
    listener.onDisconnected(this);
  }
}
