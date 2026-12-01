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

  // [ÔN TẬP] Mỗi request (kể cả PING) chờ phản hồi tối đa 20 giây
  private static final long REQUEST_TIMEOUT_SEC = 20;
  /** PING mỗi 15 s; không có PONG sau 20 s (REQUEST_TIMEOUT_SEC) thì coi như mất kết nối và đóng socket. */
  // [ÔN TẬP] Cứ 15 giây gửi 1 PING
  private static final long HEARTBEAT_INTERVAL_SEC = 15;

  private final SSLSocket socket;
  private final NdjsonReader reader;
  private final OutputStream out;
  private final Listener listener;
  // [ÔN TẬP] Khóa ghi: không cho 2 luồng ghi xen kẽ làm trộn byte của 2 gói JSON
  private final ReentrantLock sendLock = new ReentrantLock();
  // [ÔN TẬP] Bảng chờ: requestId -> "phiếu hẹn" đợi gói phản hồi cùng requestId
  private final ConcurrentHashMap<String, CompletableFuture<Packet>> pending = new ConcurrentHashMap<>();
  // [ÔN TẬP] Cờ đã đóng; AtomicBoolean để close() chỉ chạy 1 lần dù nhiều luồng gọi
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
    // [ÔN TẬP] B1: tạo SSLContext CHỈ tin file server.crt
    SSLContext ctx = trustOnly(trustedCert);
    // [ÔN TẬP] B2: socket TCP thường (chưa mã hóa)
    Socket plain = new Socket();
    try {
      // [ÔN TẬP] B3: kết nối TCP (bắt tay 3 bước), quá 10 s thì bỏ
      plain.connect(new InetSocketAddress(host, port), 10_000);
      // [ÔN TẬP] B4: bọc socket TCP thành socket TLS
      SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true);
      SSLParameters p = s.getSSLParameters();
      // [ÔN TẬP] B5: kiểm hostname: IP/tên mình gõ phải có trong SAN của chứng chỉ -> chống giả mạo (MITM)
      p.setEndpointIdentificationAlgorithm("HTTPS"); // CN/SAN phải khớp host
      // [ÔN TẬP] Client cũng chỉ chấp nhận TLS 1.2/1.3
      p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
      s.setSSLParameters(p);
      // [ÔN TẬP] Bắt tay TLS quá 10 s thì báo lỗi, không treo mãi
      s.setSoTimeout(10_000);
      // [ÔN TẬP] B6: bắt tay TLS: nhận cert Server, kiểm chữ ký + hạn + SAN, thỏa thuận khóa mã hóa
      s.startHandshake();
      // [ÔN TẬP] Bắt tay xong: bỏ timeout đọc (phát hiện mất mạng giao cho heartbeat)
      s.setSoTimeout(0);
      return new TlsControlClient(s, listener);
    } catch (IOException | RuntimeException e) {
      try {
        // [ÔN TẬP] Lỗi giữa chừng: đóng socket TCP để không rò tài nguyên
        plain.close();
      } catch (IOException ignored) {
        // đã lỗi sẵn, chỉ dọn tài nguyên
      }
      throw e;
    }
  }

  static SSLContext trustOnly(Path crt) throws IOException {
    try (InputStream in = Files.newInputStream(crt)) {
      // [ÔN TẬP] Đọc file server.crt (chuẩn X.509) thành đối tượng chứng chỉ
      Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(in);
      // [ÔN TẬP] Tạo TrustStore = kho "những ai mình tin"
      KeyStore ts = KeyStore.getInstance(KeyStore.getDefaultType());
      // [ÔN TẬP] Kho rỗng: KHÔNG tin CA nào của hệ điều hành
      ts.load(null, null);
      // [ÔN TẬP] Chỉ thêm đúng 1 chứng chỉ của Server nhóm (certificate pinning)
      ts.setCertificateEntry("zalochat-server", cert);
      // [ÔN TẬP] TrustManager = bộ phận kiểm chứng chỉ Server gửi tới
      TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      // [ÔN TẬP] Cho TrustManager dùng kho chỉ có 1 cert ở trên
      tmf.init(ts);
      SSLContext ctx = SSLContext.getInstance("TLS");
      // [ÔN TẬP] Client không cần private key (null), chỉ cần TrustManager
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
    // [ÔN TẬP] Hẹn giờ lặp: 15 s gửi PING 1 lần
    hb.scheduleWithFixedDelay(
        () ->
            // [ÔN TẬP] Gửi PING như 1 request bình thường (có hạn 20 s)
            request(PacketType.PING, Map.of())
                .whenComplete(
                    (pong, err) -> {
                      // [ÔN TẬP] Không có PONG trong 20 s -> coi như mất mạng -> đóng -> kích hoạt Auto-Reconnect
                      if (err != null) close(); // quá 20 s không có PONG, hoặc ghi lỗi
                      // [ÔN TẬP] Có PONG: lấy giờ Server để bù lệch đồng hồ
                      else if (pong.type() == PacketType.PONG) onServerTime.accept(pong.payload().path("serverTimeMs").asLong());
                    }),
        HEARTBEAT_INTERVAL_SEC, HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS);
  }

  public boolean isOpen() {
    return !closed.get();
  }

  /** Gửi request và nhận phản hồi cùng requestId (có thể là gói ERROR). */
  public CompletableFuture<Packet> request(PacketType type, Object payload) {
    // [ÔN TẬP] Mỗi request có 1 mã riêng để ghép với phản hồi
    String id = UUID.randomUUID().toString();
    // [ÔN TẬP] "Phiếu hẹn" tự hết hạn sau 20 s
    CompletableFuture<Packet> f = new CompletableFuture<Packet>().orTimeout(REQUEST_TIMEOUT_SEC, TimeUnit.SECONDS);
    // [ÔN TẬP] Ghi vào bảng chờ
    pending.put(id, f);
    // [ÔN TẬP] Xong hay hết hạn đều xóa khỏi bảng -> không rò bộ nhớ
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
          // [ÔN TẬP] Giữ khóa trước khi ghi socket
          sendLock.lock();
          try {
            // [ÔN TẬP] Ghi 1 dòng JSON + xuống dòng (NDJSON)
            out.write(data);
            out.flush();
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          } finally {
            // [ÔN TẬP] Luôn nhả khóa trong finally
            sendLock.unlock();
          }
        },
        sender);
  }

  private void readLoop() {
    try {
      String line;
      // [ÔN TẬP] Luồng đọc chạy suốt: đọc từng dòng JSON từ Server
      while ((line = readSafely()) != null) {
        if (line.isEmpty()) continue;
        Packet p;
        try {
          p = Packet.parse(line);
        } catch (IllegalArgumentException e) {
          continue; // bỏ qua gói hỏng
        }
        // [ÔN TẬP] Có requestId khớp bảng chờ -> đây là phản hồi của 1 request
        CompletableFuture<Packet> f = p.requestId() == null ? null : pending.remove(p.requestId());
        // [ÔN TẬP] Trả kết quả cho người đang đợi
        if (f != null) f.complete(p);
        // [ÔN TẬP] Không khớp -> gói Server chủ động đẩy (tin mới, presence, typing...)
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
    // [ÔN TẬP] Chỉ lần gọi đầu được chạy (idempotent)
    if (!closed.compareAndSet(false, true)) return;
    try {
      socket.close();
    } catch (IOException ignored) {
      // đang đóng
    }
    sender.shutdownNow();
    ScheduledExecutorService hb = heartbeat;
    if (hb != null) hb.shutdownNow();
    // [ÔN TẬP] Báo lỗi cho mọi request đang chờ để không ai treo
    pending.values().forEach(f -> f.completeExceptionally(new IOException("Connection closed")));
    // [ÔN TẬP] Báo ClientApp: mất kết nối -> bắt đầu Auto-Reconnect
    listener.onDisconnected(this);
  }
}
