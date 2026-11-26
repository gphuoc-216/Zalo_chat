package com.zalochat.server.network;

import com.zalochat.shared.protocol.NdjsonReader;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.TimeUtil;
import com.zalochat.server.config.SslContextFactory;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Một kết nối client trên Port 5000: TCP_CONNECTED → TLS_READY → AUTHENTICATED → CLOSED. */
public final class ClientSession {

  public enum State { TCP_CONNECTED, TLS_READY, AUTHENTICATED, CLOSED }

  private static final Logger log = LoggerFactory.getLogger(ClientSession.class);
  private static final int HANDSHAKE_TIMEOUT_MS = 10_000;
  private static final int PRE_AUTH_IDLE_TIMEOUT_MS = 60_000;
  private static final int SEND_QUEUE_CAPACITY = 500;
  /** Dấu hiệu "ghi nốt hàng đợi rồi đóng socket". */
  private static final Packet CLOSE_MARKER = new Packet(null, PacketType.ERROR, 0, null);

  private final SSLSocket socket;
  private final NdjsonReader reader;
  private final OutputStream out;
  private final ReentrantLock sendLock = new ReentrantLock();
  private final AtomicBoolean cleanedUp = new AtomicBoolean(false);
  private final ArrayBlockingQueue<Packet> sendQueue = new ArrayBlockingQueue<>(SEND_QUEUE_CAPACITY);
  private final AtomicBoolean writerStarted = new AtomicBoolean(false);
  private volatile Thread writer;
  private volatile long lastHeartbeatMs = TimeUtil.nowMs();
  private volatile State state = State.TCP_CONNECTED;
  private volatile long userId;
  private volatile String username;
  private volatile String displayName;
  private int violations; // chỉ đọc/ghi từ luồng đọc của session

  public ClientSession(SSLSocket socket) throws IOException {
    this.socket = socket;
    this.reader = new NdjsonReader(socket.getInputStream());
    this.out = new BufferedOutputStream(socket.getOutputStream());
  }

  /** Bắt tay TLS (chỉ TLS 1.2/1.3); chưa đăng nhập thì có idle timeout để chống giữ kết nối rỗng. */
  public void startTls() throws IOException {
    socket.setEnabledProtocols(SslContextFactory.PROTOCOLS);
    socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
    socket.startHandshake();
    socket.setSoTimeout(PRE_AUTH_IDLE_TIMEOUT_MS);
    state = State.TLS_READY;
  }

  public String readLine() throws IOException {
    return reader.readLine();
  }

  /**
   * Xếp gói vào hàng đợi gửi (không chặn); 1 luồng ghi riêng của session ghi tuần tự. Hàng đợi đầy = client đọc quá chậm
   * → ngắt riêng client đó để không kéo chậm broadcast nhóm. @return false nếu session đã đóng hoặc bị ngắt vì đầy hàng đợi.
   */
  public boolean send(Packet p) {
    if (state == State.CLOSED) return false;
    startWriter();
    if (!sendQueue.offer(p)) {
      log.warn("Slow consumer {}: send queue full ({}), disconnecting", remoteAddress(), SEND_QUEUE_CAPACITY);
      close();
      return false;
    }
    return true;
  }

  /** Ghi hết các gói đang chờ rồi mới đóng socket (dùng sau gói lỗi cuối cùng). */
  public void closeAfterFlush() {
    startWriter();
    if (!sendQueue.offer(CLOSE_MARKER)) close();
  }

  private void startWriter() {
    if (!writerStarted.compareAndSet(false, true)) return;
    Thread t = new Thread(this::writeLoop, "session-writer");
    t.setDaemon(true);
    writer = t;
    t.start();
  }

  private void writeLoop() {
    try {
      while (true) {
        Packet p = sendQueue.take();
        if (p == CLOSE_MARKER) break;
        if (!writeNow(p)) return;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    close();
  }

  /** Ghi đồng bộ dưới sendLock. @return false nếu ghi lỗi (socket đã được đóng). */
  private boolean writeNow(Packet p) {
    byte[] data = (p.toJson() + "\n").getBytes(StandardCharsets.UTF_8);
    sendLock.lock();
    try {
      out.write(data);
      out.flush();
      return true;
    } catch (IOException e) {
      log.debug("send failed: {}", e.getClass().getSimpleName());
      close();
      return false;
    } finally {
      sendLock.unlock();
    }
  }

  /** Đá phiên: ghi đồng bộ FORCE_LOGOUT (không qua hàng đợi, để chắc chắn tới nơi) rồi đóng socket. */
  public void kick(String reason) {
    writeNow(Packet.of(null, PacketType.FORCE_LOGOUT, Map.of("reason", reason)));
    close();
  }

  /** Gán danh tính TRƯỚC khi đưa vào registry để cleanup luôn gỡ đúng. */
  public void setIdentity(long userId, String username, String displayName) {
    this.userId = userId;
    this.username = username;
    this.displayName = displayName;
  }

  public void markAuthenticated() throws IOException {
    socket.setSoTimeout(0); // phát hiện zombie do PresenceService quét theo lastHeartbeatMs
    touchHeartbeat();
    state = State.AUTHENTICATED;
  }

  /** Ghi nhận PING (hoặc vừa đăng nhập). */
  public void touchHeartbeat() {
    lastHeartbeatMs = TimeUtil.nowMs();
  }

  public long getLastHeartbeatMs() {
    return lastHeartbeatMs;
  }

  public int registerViolation() {
    return ++violations;
  }

  /** Dọn dẹp idempotent: chỉ lần gọi đầu chạy {@code onClose}, rồi đóng socket. */
  public void closeOnce(Runnable onClose) {
    if (!cleanedUp.compareAndSet(false, true)) return;
    state = State.CLOSED;
    try {
      onClose.run();
    } finally {
      close();
    }
  }

  public void close() {
    try {
      socket.close();
    } catch (IOException e) {
      log.debug("close socket: {}", e.getMessage());
    }
    Thread w = writer;
    if (w != null && w != Thread.currentThread()) w.interrupt();
  }

  public boolean isAuthenticated() {
    return state == State.AUTHENTICATED;
  }

  public State getState() {
    return state;
  }

  public long getUserId() {
    return userId;
  }

  public String getUsername() {
    return username;
  }

  public String getDisplayName() {
    return displayName;
  }

  public void setDisplayName(String displayName) {
    this.displayName = displayName;
  }

  /** IP của client (đã bỏ scope-id IPv6) — Server báo cho đối phương để gửi UDP thoại trực tiếp. */
  public String remoteIp() {
    java.net.InetAddress a = socket.getInetAddress();
    if (a == null) return null;
    String h = a.getHostAddress();
    int pct = h.indexOf('%');
    return pct > 0 ? h.substring(0, pct) : h;
  }

  public SocketAddress remoteAddress() {
    return socket.getRemoteSocketAddress();
  }
}
