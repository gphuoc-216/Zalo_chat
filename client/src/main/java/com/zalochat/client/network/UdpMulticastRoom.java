package com.zalochat.client.network;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.shared.util.JsonUtil;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chương 10 — phòng chat UDP Multicast (mặc định 239.1.1.1:8000, TTL=1 nên gói không qua router). Chỉ các máy đã joinGroup mới nhận.
 * Gói: {@code {"type":"UDP_MULTICAST","room":"239.1.1.1:8000","sender":"..","content":"..","sentTimeMs":..}}.
 */
public final class UdpMulticastRoom implements AutoCloseable {

  public static final String DEFAULT_GROUP = "239.1.1.1";
  public static final int DEFAULT_PORT = 8000;

  public record Incoming(String sender, String content, long sentTimeMs, long receivedAtMs, boolean clockSkew) {
    public long displayTimeMs() {
      return clockSkew ? receivedAtMs : sentTimeMs;
    }
  }

  private static final Logger log = LoggerFactory.getLogger(UdpMulticastRoom.class);
  private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

  private final String username;
  private final Consumer<Incoming> listener;
  private final ExecutorService sender =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "udp-multicast-send");
            t.setDaemon(true);
            return t;
          });
  private MulticastSocket socket;
  private InetSocketAddress group;
  private List<NetworkInterface> nifs = List.of();
  private boolean closedForGood;
  /** Khóa (người gửi | giờ gửi | nội dung) của các tin vừa nhận: hai máy chung nhiều mạng (Wi-Fi + Radmin) nhận 1 tin nhiều lần → chỉ hiện 1 lần. */
  private final Map<String, Boolean> recent = java.util.Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, false) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
      return size() > 128;
    }
  });

  public UdpMulticastRoom(String username, Consumer<Incoming> listener) {
    this.username = username;
    this.listener = listener;
  }

  /**
   * Tham gia nhóm trên MỌI card mạng IPv4 đang chạy (Wi-Fi, LAN, Radmin/VPN, VMware...): chọn 1 card dễ chọn nhầm card ảo
   * (VMware VMnet) khiến máy khác trên Radmin không nhận được tin. Không có card thật thì dùng loopback (demo 1 máy).
   */
  public void join(String groupAddress, int port) throws IOException {
    List<NetworkInterface> all = multicastInterfaces();
    if (all.isEmpty() && loopbackInterface() != null) all = List.of(loopbackInterface());
    join(groupAddress, port, all);
  }

  public void join(String groupAddress, int port, NetworkInterface iface) throws IOException {
    join(groupAddress, port, iface == null ? List.<NetworkInterface>of() : List.of(iface));
  }

  /**
   * @param groupAddress IPv4 lớp D 224.0.0.0 – 239.255.255.255
   * @throws IOException (kèm gợi ý) khi hệ điều hành/tường lửa/card mạng chặn multicast; socket được đóng sạch, UI nên đề nghị dùng Group Chat TCP qua Server
   */
  public synchronized void join(String groupAddress, int port, List<NetworkInterface> ifaces) throws IOException {
    if (closedForGood) throw new IOException("Đã đóng");
    if (socket != null) throw new IllegalStateException("Đang ở trong phòng, hãy rời nhóm trước");
    if (port < 1 || port > 65_535) throw new IllegalArgumentException("Cổng không hợp lệ");
    InetAddress addr = parseGroup(groupAddress);
    if (ifaces.isEmpty()) throw new IOException("Không có card mạng IPv4 nào hỗ trợ multicast. Hãy dùng Group Chat TCP qua Server.");
    MulticastSocket s = new MulticastSocket(null);
    InetSocketAddress g = new InetSocketAddress(addr, port);
    List<NetworkInterface> joined = new ArrayList<>();
    try {
      s.setReuseAddress(true); // nhiều cửa sổ/ứng dụng trên cùng máy cùng nghe cổng này
      s.bind(new InetSocketAddress(port));
      s.setTimeToLive(1); // chỉ trong LAN, không qua router
      IOException last = null;
      for (NetworkInterface iface : ifaces) {
        try {
          s.joinGroup(g, iface); // API Java 17 (có chỉ định interface), không dùng joinGroup(InetAddress) deprecated
          joined.add(iface);
        } catch (IOException e) { // 1 card từ chối multicast không làm hỏng các card khác
          last = e;
        }
      }
      if (joined.isEmpty()) throw last != null ? last : new IOException("không card nào nhận multicast");
      s.setNetworkInterface(joined.get(0));
    } catch (IOException | RuntimeException e) {
      s.close();
      throw new IOException("Không tham gia được nhóm " + groupAddress + ":" + port + " (" + e.getMessage()
          + "). Tường lửa hoặc card mạng có thể đang chặn multicast — hãy dùng Group Chat TCP qua Server.", e);
    }
    socket = s;
    group = g;
    nifs = List.copyOf(joined);
    Thread t = new Thread(() -> receiveLoop(s), "udp-multicast-recv");
    t.setDaemon(true);
    t.start();
  }

  public synchronized boolean isJoined() {
    return socket != null;
  }

  public synchronized String describe() {
    return socket == null ? "" : group.getAddress().getHostAddress() + ":" + group.getPort() + " qua "
        + String.join(", ", nifs.stream().map(NetworkInterface::getDisplayName).toList());
  }

  /** Rời nhóm: leaveGroup rồi đóng socket (luôn đóng, kể cả khi leaveGroup lỗi). An toàn khi gọi nhiều lần. */
  public synchronized void leave() {
    MulticastSocket s = socket;
    socket = null;
    if (s == null) return;
    try {
      for (NetworkInterface nif : nifs) {
        try {
          s.leaveGroup(group, nif);
        } catch (IOException e) {
          log.debug("leaveGroup: {}", e.toString());
        }
      }
    } finally {
      s.close();
    }
  }

  public CompletableFuture<Void> send(String content) {
    if (content == null || content.isBlank() || content.codePointCount(0, content.length()) > UdpP2pChat.MAX_CONTENT_CHARS) {
      return CompletableFuture.failedFuture(new IllegalArgumentException("Tin nhắn phải từ 1 đến " + UdpP2pChat.MAX_CONTENT_CHARS + " ký tự"));
    }
    MulticastSocket s;
    InetSocketAddress g;
    List<NetworkInterface> out;
    synchronized (this) {
      s = socket;
      g = group;
      out = nifs;
    }
    if (s == null) return CompletableFuture.failedFuture(new IOException("Chưa tham gia nhóm"));
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "UDP_MULTICAST");
    m.put("room", g.getAddress().getHostAddress() + ":" + g.getPort());
    m.put("sender", username);
    m.put("content", content);
    m.put("sentTimeMs", System.currentTimeMillis());
    byte[] data = JsonUtil.toJson(m).getBytes(StandardCharsets.UTF_8);
    return CompletableFuture.runAsync(
        () -> {
          IOException last = null;
          int ok = 0;
          for (NetworkInterface nif : out) { // gửi ra từng card; chỉ luồng sender đổi card gửi nên không tranh chấp
            try {
              s.setNetworkInterface(nif);
              s.send(new DatagramPacket(data, data.length, g));
              ok++;
            } catch (IOException e) {
              last = e;
            }
          }
          if (ok == 0 && last != null) throw new java.io.UncheckedIOException(last);
        },
        sender);
  }

  private void receiveLoop(MulticastSocket s) {
    byte[] buf = new byte[65_535];
    try {
      while (!s.isClosed()) {
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
          s.receive(p);
        } catch (IOException e) {
          if (s.isClosed()) break;
          log.debug("multicast receive: {}", e.toString());
          continue;
        }
        try {
          handle(p);
        } catch (RuntimeException e) {
          log.warn("Bỏ qua gói multicast lỗi: {}", e.toString());
        }
      }
    } finally {
      s.close();
    }
  }

  private void handle(DatagramPacket p) {
    JsonNode n;
    try {
      n = JsonUtil.MAPPER.readTree(new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      return;
    }
    if (n == null || !"UDP_MULTICAST".equals(n.path("type").asText()) || !n.path("content").isTextual()) return;
    String from = n.path("sender").asText("?");
    if (from.length() > 50) from = from.substring(0, 50);
    // Multicast loopback làm máy gửi nghe lại chính gói của mình: UI đã tự hiện tin đi nên bỏ gói trùng tên + xuất phát từ máy này
    if (from.equals(username) && isLocal(p.getAddress())) return;
    long sent = n.path("sentTimeMs").asLong(0);
    if (recent.put(from + "|" + sent + "|" + n.get("content").asText(), Boolean.TRUE) != null) return; // cùng tin đến qua card khác
    long now = System.currentTimeMillis();
    listener.accept(new Incoming(from, n.get("content").asText(), sent, now, Math.abs(now - sent) > UdpP2pChat.CLOCK_SKEW_MS));
  }

  private static boolean isLocal(InetAddress a) {
    if (a.isLoopbackAddress() || a.isAnyLocalAddress()) return true;
    try {
      return NetworkInterface.getByInetAddress(a) != null;
    } catch (SocketException e) {
      return false;
    }
  }

  static InetAddress parseGroup(String s) {
    if (s == null || !IPV4.matcher(s.trim()).matches()) throw new IllegalArgumentException("Địa chỉ nhóm phải là IPv4 dạng 239.1.1.1");
    try {
      InetAddress a = InetAddress.getByName(s.trim()); // chỉ literal IPv4 nên không truy vấn DNS
      if (!a.isMulticastAddress()) throw new IllegalArgumentException("Địa chỉ nhóm phải nằm trong 224.0.0.0 – 239.255.255.255");
      return a;
    } catch (java.net.UnknownHostException e) {
      throw new IllegalArgumentException("Địa chỉ nhóm không hợp lệ");
    }
  }

  /** Mọi card IPv4 đang chạy, hỗ trợ multicast, không phải loopback và có địa chỉ không phải 169.254.x.x. */
  public static List<NetworkInterface> multicastInterfaces() {
    List<NetworkInterface> out = new ArrayList<>();
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
        if (ni.getInterfaceAddresses().stream().anyMatch(a -> a.getAddress() instanceof Inet4Address v4 && !v4.isLinkLocalAddress())) out.add(ni);
      }
    } catch (SocketException e) {
      log.debug("Liệt kê card mạng lỗi: {}", e.toString());
    }
    return out;
  }

  /** Card IPv4 đang chạy, hỗ trợ multicast; ưu tiên card thật (không loopback, không 169.254.x.x, không ảo), rồi tới loopback (test 1 máy). null nếu không có. */
  public static NetworkInterface pickInterface() {
    List<NetworkInterface> real = new ArrayList<>();
    NetworkInterface loop = null;
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || !ni.supportsMulticast() || ni.getInterfaceAddresses().stream().noneMatch(a -> a.getAddress() instanceof Inet4Address)) continue;
        if (ni.isLoopback()) loop = ni;
        else if (!ni.isVirtual() && ni.getInterfaceAddresses().stream().anyMatch(a -> a.getAddress() instanceof Inet4Address v4 && !v4.isLinkLocalAddress())) real.add(ni);
      }
    } catch (SocketException e) {
      log.debug("Liệt kê card mạng lỗi: {}", e.toString());
    }
    return real.isEmpty() ? loop : real.get(0);
  }

  /** Card loopback hỗ trợ multicast (null nếu hệ điều hành không có) — dùng khi demo/test 1 máy không cần mạng thật. */
  public static NetworkInterface loopbackInterface() {
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (ni.isUp() && ni.isLoopback() && ni.supportsMulticast()) return ni;
      }
    } catch (SocketException e) {
      log.debug("Liệt kê card mạng lỗi: {}", e.toString());
    }
    return null;
  }

  @Override
  public void close() {
    synchronized (this) {
      closedForGood = true;
    }
    leave();
    sender.shutdownNow();
  }
}
