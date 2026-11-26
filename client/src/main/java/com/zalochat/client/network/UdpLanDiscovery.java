package com.zalochat.client.network;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chương 9 — UDP Broadcast Discovery (không qua Server). Gửi {@code DISCOVER_CHAT|<username>|<localUdpPort>} tới broadcast; máy nhận
 * trả Unicast {@code CHAT_PEER|<username>|<localUdpPort>} về đúng IP:port nguồn. Gói của chính mình bị lọc (cùng IP cục bộ + cùng localUdpPort).
 */
public final class UdpLanDiscovery implements AutoCloseable {

  public static final int DEFAULT_PORT = 7000;
  public static final long SCAN_COOLDOWN_MS = 3_000;

  /** Peer tìm thấy: port là cổng UDP P2P (6000..6999) của họ, không phải cổng discovery. */
  public record Peer(String username, InetAddress address, int port) {
    public String hostPort() {
      return address.getHostAddress() + ":" + port;
    }
  }

  private static final Logger log = LoggerFactory.getLogger(UdpLanDiscovery.class);

  private final String username;
  private final int localUdpPort;
  private final int discoveryPort;
  private final LongSupplier clock;
  private final Consumer<Peer> onPeer;
  private final List<InetSocketAddress> extraTargets = new CopyOnWriteArrayList<>();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private DatagramSocket socket;
  private boolean fallback;
  private long lastScanMs = Long.MIN_VALUE / 2;

  public UdpLanDiscovery(String username, int localUdpPort, int discoveryPort, Consumer<Peer> onPeer) {
    this(username, localUdpPort, discoveryPort, onPeer, System::currentTimeMillis);
  }

  /** @param clock nguồn thời gian (đưa vào để test rate-limit không phải ngủ thật) */
  public UdpLanDiscovery(String username, int localUdpPort, int discoveryPort, Consumer<Peer> onPeer, LongSupplier clock) {
    this.username = username;
    this.localUdpPort = localUdpPort;
    this.discoveryPort = discoveryPort;
    this.onPeer = onPeer;
    this.clock = clock;
  }

  /** Bind cổng discovery (SO_REUSEADDR trước khi bind). Bị chiếm → bind cổng ngẫu nhiên để vẫn quét được (xem {@link #isFallback()}). */
  public synchronized void start() throws IOException {
    DatagramSocket s = new DatagramSocket(null);
    try {
      s.setReuseAddress(true);
      s.setBroadcast(true);
      s.bind(new InetSocketAddress(discoveryPort));
    } catch (SocketException busy) {
      s.close();
      log.info("Cổng discovery {} đang bận ({}), dùng cổng ngẫu nhiên", discoveryPort, busy.getMessage());
      s = new DatagramSocket(null);
      s.setBroadcast(true);
      s.bind(new InetSocketAddress(0));
      fallback = true;
    }
    socket = s;
    DatagramSocket bound = s;
    Thread t = new Thread(() -> listen(bound), "udp-lan-discovery");
    t.setDaemon(true);
    t.start();
  }

  public boolean isFallback() {
    return fallback;
  }

  public int boundPort() {
    return socket.getLocalPort();
  }

  /** Mô tả trạng thái cho UI. */
  public String statusText() {
    return fallback
        ? "Cổng " + discoveryPort + " đang bị ứng dụng khác chiếm — dùng cổng " + boundPort() + ". Vẫn quét được, nhưng máy khác chỉ tìm thấy bạn khi bạn quét trước."
        : "Đang lắng nghe quảng bá trên cổng " + boundPort();
  }

  /** Thêm đích quét ngoài broadcast (vd. 127.0.0.1:cổng-của-peer khi demo/test 1 máy). */
  public void addTarget(InetSocketAddress target) {
    extraTargets.add(target);
  }

  /** @return số ms còn phải chờ trước lần quét kế tiếp (0 = quét được ngay). */
  public synchronized long cooldownRemainingMs() {
    return Math.max(0, SCAN_COOLDOWN_MS - (clock.getAsLong() - lastScanMs));
  }

  /** Phát DISCOVER_CHAT. @return false nếu chưa đủ 3 giây từ lần quét trước (không gửi gì). */
  public boolean scan() throws IOException {
    synchronized (this) {
      long now = clock.getAsLong();
      if (now - lastScanMs < SCAN_COOLDOWN_MS) return false;
      lastScanMs = now;
    }
    byte[] data = ("DISCOVER_CHAT|" + username + "|" + localUdpPort).getBytes(StandardCharsets.UTF_8);
    IOException last = null;
    boolean sent = false;
    for (InetSocketAddress target : targets()) {
      try {
        socket.send(new DatagramPacket(data, data.length, target));
        sent = true;
      } catch (IOException e) {
        last = e;
        log.debug("Không gửi được tới {}: {}", target, e.toString());
      }
    }
    if (!sent && last != null) throw last;
    return true;
  }

  private List<InetSocketAddress> targets() {
    List<InetSocketAddress> out = new ArrayList<>();
    try {
      out.add(new InetSocketAddress(InetAddress.getByName("255.255.255.255"), discoveryPort));
      out.add(new InetSocketAddress(InetAddress.getLoopbackAddress(), discoveryPort)); // demo nhiều cửa sổ trên 1 máy
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
          if (ia.getBroadcast() != null) out.add(new InetSocketAddress(ia.getBroadcast(), discoveryPort)); // broadcast của từng subnet IPv4
        }
      }
    } catch (IOException e) {
      log.debug("Liệt kê card mạng lỗi: {}", e.toString());
    }
    out.addAll(extraTargets);
    return out;
  }

  private void listen(DatagramSocket s) {
    byte[] buf = new byte[512];
    while (!closed.get() && !s.isClosed()) {
      DatagramPacket p = new DatagramPacket(buf, buf.length);
      try {
        s.receive(p);
        handle(s, p);
      } catch (IOException e) {
        // Windows: gửi tới cổng không có ai nghe sẽ làm receive() kế tiếp ném "connection reset" — bỏ qua và nghe tiếp
        if (closed.get() || s.isClosed()) break;
        log.debug("discovery receive: {}", e.toString());
      } catch (RuntimeException e) {
        log.warn("discovery handler lỗi: {}", e.toString());
      }
    }
  }

  private void handle(DatagramSocket s, DatagramPacket p) throws IOException {
    String msg = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
    String[] parts = msg.split("\\|", -1);
    if (parts.length != 3 || !validName(parts[1])) return;
    int port;
    try {
      port = Integer.parseInt(parts[2]);
    } catch (NumberFormatException e) {
      return;
    }
    if (port < 1 || port > 65_535 || isSelf(p.getAddress(), port)) return;
    switch (parts[0]) {
      case "DISCOVER_CHAT" -> {
        byte[] reply = ("CHAT_PEER|" + username + "|" + localUdpPort).getBytes(StandardCharsets.UTF_8);
        s.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort())); // Unicast về đúng nơi gửi
      }
      case "CHAT_PEER" -> onPeer.accept(new Peer(parts[1], p.getAddress(), port));
      default -> { }
    }
  }

  private static boolean validName(String n) {
    return !n.isEmpty() && n.length() <= 50 && n.chars().noneMatch(Character::isISOControl);
  }

  private boolean isSelf(InetAddress from, int udpPort) {
    if (udpPort != localUdpPort) return false;
    if (from.isLoopbackAddress() || from.isAnyLocalAddress()) return true;
    try {
      return NetworkInterface.getByInetAddress(from) != null;
    } catch (SocketException e) {
      return false;
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    DatagramSocket s = socket;
    if (s != null) s.close();
  }
}
