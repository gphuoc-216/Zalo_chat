package com.zalochat.client.network;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.shared.util.JsonUtil;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chương 8 — UDP Unicast P2P trực tiếp (không Server), best-effort: có thể mất / đảo / trùng gói.
 * Gói JSON UTF-8: {@code {"type":"UDP_P2P","sender":"..","content":"..","seq":1,"sentTimeMs":..}}.
 * 1 luồng nền gọi receive() liên tục + 1 luồng riêng để gửi.
 */
public final class UdpP2pChat implements AutoCloseable {

  public static final int PORT_MIN = 6000;
  public static final int PORT_MAX = 6999;
  /** Hai máy không có Server chung → lệch giờ quá ngần này thì hiển thị theo giờ nhận. */
  public static final long CLOCK_SKEW_MS = 60_000;
  public static final int MAX_CONTENT_CHARS = 1_000; // giữ datagram dưới MTU phổ biến sau khi mã hóa UTF-8/JSON

  /** lost = số gói bị mất ngay trước gói này (theo seq); outOfOrder = gói đến muộn hoặc trùng (seq không lớn hơn gói đã thấy). */
  public record Incoming(
      String sender, InetSocketAddress from, String content, long seq, long sentTimeMs, long receivedAtMs, boolean clockSkew, long lost, boolean outOfOrder) {
    /** Giờ để hiển thị: giờ gửi, hoặc giờ nhận cục bộ nếu đồng hồ hai máy lệch quá 60 s. */
    public long displayTimeMs() {
      return clockSkew ? receivedAtMs : sentTimeMs;
    }
  }

  private static final Logger log = LoggerFactory.getLogger(UdpP2pChat.class);

  private final String username;
  private final DatagramSocket socket;
  private final Consumer<Incoming> listener;
  private final ConcurrentHashMap<String, AtomicLong> sendSeq = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> lastSeen = new ConcurrentHashMap<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final ExecutorService sender =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "udp-p2p-send");
            t.setDaemon(true);
            return t;
          });

  private UdpP2pChat(String username, DatagramSocket socket, Consumer<Incoming> listener) {
    this.username = username;
    this.socket = socket;
    this.listener = listener;
  }

  /** @param preferredPort 0 = tự chọn cổng trống trong 6000..6999; ngược lại dùng đúng cổng đó. @throws IOException hết cổng / cổng bận. */
  public static UdpP2pChat open(String username, int preferredPort, Consumer<Incoming> listener) throws IOException {
    DatagramSocket s = null;
    if (preferredPort > 0) {
      s = new DatagramSocket(preferredPort);
    } else {
      int span = PORT_MAX - PORT_MIN + 1;
      int start = (int) (Math.random() * span);
      for (int i = 0; i < span && s == null; i++) {
        try {
          s = new DatagramSocket(PORT_MIN + (start + i) % span);
        } catch (SocketException busy) {
          // cổng này đã có người dùng: thử cổng kế tiếp
        }
      }
      if (s == null) throw new IOException("Không còn cổng UDP trống trong dải " + PORT_MIN + ".." + PORT_MAX);
    }
    UdpP2pChat chat = new UdpP2pChat(username, s, listener);
    Thread t = new Thread(chat::receiveLoop, "udp-p2p-recv");
    t.setDaemon(true);
    t.start();
    return chat;
  }

  public int localPort() {
    return socket.getLocalPort();
  }

  /** Gửi bất đồng bộ (luồng gửi riêng). @return seq của gói (tăng dần theo từng peer đích). */
  public CompletableFuture<Long> send(InetSocketAddress to, String content) {
    if (content == null || content.isBlank() || content.codePointCount(0, content.length()) > MAX_CONTENT_CHARS) {
      return CompletableFuture.failedFuture(new IllegalArgumentException("Tin nhắn phải từ 1 đến " + MAX_CONTENT_CHARS + " ký tự"));
    }
    String key = to.getAddress().getHostAddress() + ":" + to.getPort();
    long seq = sendSeq.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "UDP_P2P");
    m.put("sender", username);
    m.put("content", content);
    m.put("seq", seq);
    m.put("sentTimeMs", System.currentTimeMillis());
    byte[] data = JsonUtil.toJson(m).getBytes(StandardCharsets.UTF_8);
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            socket.send(new DatagramPacket(data, data.length, to));
            return seq;
          } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
          }
        },
        sender);
  }

  private void receiveLoop() {
    byte[] buf = new byte[65_535];
    try {
      while (!closed.get() && !socket.isClosed()) {
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
          socket.receive(p);
        } catch (IOException e) {
          // Windows: gửi tới cổng không ai nghe làm receive() ném "connection reset" — bỏ qua và nghe tiếp
          if (closed.get() || socket.isClosed()) break;
          log.debug("p2p receive: {}", e.toString());
          continue;
        }
        try {
          Incoming in = parse(p);
          if (in != null) listener.accept(in);
        } catch (RuntimeException e) {
          log.warn("Bỏ qua gói UDP_P2P lỗi: {}", e.toString());
        }
      }
    } finally {
      socket.close();
    }
  }

  private Incoming parse(DatagramPacket p) {
    JsonNode n;
    try {
      n = JsonUtil.MAPPER.readTree(new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      return null;
    }
    if (n == null || !"UDP_P2P".equals(n.path("type").asText()) || !n.path("content").isTextual() || !n.path("seq").canConvertToLong()) return null;
    String sender = n.path("sender").asText("?");
    if (sender.length() > 50) sender = sender.substring(0, 50);
    String content = n.get("content").asText();
    if (content.length() > MAX_CONTENT_CHARS * 2) return null;
    long seq = n.get("seq").asLong();
    long sent = n.path("sentTimeMs").asLong(0);
    long now = System.currentTimeMillis();
    InetSocketAddress from = new InetSocketAddress(p.getAddress(), p.getPort());
    String key = from + "/" + sender;
    Long last = lastSeen.get(key);
    long lost = 0;
    boolean ooo = false;
    if (last != null) {
      if (seq > last + 1) lost = seq - last - 1;
      else if (seq <= last) ooo = true;
    }
    if (last == null || seq > last) lastSeen.put(key, seq);
    return new Incoming(sender, from, content, seq, sent, now, Math.abs(now - sent) > CLOCK_SKEW_MS, lost, ooo);
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    socket.close(); // đánh thức receive(); luồng nhận đóng nốt trong finally
    sender.shutdownNow();
  }
}
