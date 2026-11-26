package com.zalochat.client;

import static org.junit.jupiter.api.Assertions.*;

import com.zalochat.client.network.UdpLanDiscovery;
import com.zalochat.client.network.UdpMulticastRoom;
import com.zalochat.client.network.UdpP2pChat;
import com.zalochat.shared.util.JsonUtil;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Milestone 6: UDP thật trên 127.0.0.1 với cổng test riêng (không đụng 7000 / 8000 / tường lửa mặc định, không cần Server). */
class LanUdpIntegrationTest {

  static int freeUdpPort() throws Exception {
    try (DatagramSocket s = new DatagramSocket(0)) {
      return s.getLocalPort();
    }
  }

  static <T> T next(BlockingQueue<T> q) throws Exception {
    T t = q.poll(5, TimeUnit.SECONDS);
    assertNotNull(t, "hết thời gian chờ gói UDP");
    return t;
  }

  /** Gửi 1 gói UDP_P2P tự dựng (mô phỏng peer mất/đảo gói, lệch đồng hồ, gói rác). */
  static void raw(DatagramSocket from, int toPort, String json) throws Exception {
    byte[] d = json.getBytes(StandardCharsets.UTF_8);
    from.send(new DatagramPacket(d, d.length, new InetSocketAddress("127.0.0.1", toPort)));
  }

  static String p2pJson(long seq, long sentMs) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "UDP_P2P");
    m.put("sender", "raw");
    m.put("content", "gói " + seq);
    m.put("seq", seq);
    m.put("sentTimeMs", sentMs);
    return JsonUtil.toJson(m);
  }

  // ===================================================================== 1. Discovery (Chương 9)

  @Test
  void discoveryRepliesUnicastFiltersSelfAndRateLimits() throws Exception {
    int udpA = freeUdpPort(), udpB = freeUdpPort(), dA = freeUdpPort(), dB = freeUdpPort();
    BlockingQueue<UdpLanDiscovery.Peer> foundA = new LinkedBlockingQueue<>();
    BlockingQueue<UdpLanDiscovery.Peer> foundB = new LinkedBlockingQueue<>();
    AtomicLong now = new AtomicLong(1_000_000);
    try (UdpLanDiscovery b = new UdpLanDiscovery("binh", udpB, dB, foundB::add);
        UdpLanDiscovery a = new UdpLanDiscovery("an", udpA, dA, foundA::add, now::get)) {
      b.start();
      a.start();
      assertFalse(a.isFallback());
      a.addTarget(new InetSocketAddress("127.0.0.1", dB)); // "mạng LAN" giả: B
      // gói quảng bá của A còn quay về chính A (loopback/broadcast) → phải bị lọc, không tự phát hiện bản thân

      assertTrue(a.scan());
      UdpLanDiscovery.Peer p = next(foundA);
      assertEquals("binh", p.username());
      assertEquals(udpB, p.port(), "port trong CHAT_PEER là cổng UDP P2P của B");
      assertTrue(p.address().isLoopbackAddress());
      assertNull(foundA.poll(600, TimeUnit.MILLISECONDS), "không được tự thấy chính mình");
      assertTrue(foundB.isEmpty(), "B chỉ nhận DISCOVER_CHAT, không nhận CHAT_PEER");

      // rate limit: tối đa 1 lần / 3 giây
      assertFalse(a.scan());
      now.addAndGet(2_999);
      assertFalse(a.scan());
      assertEquals(1, a.cooldownRemainingMs());
      now.addAndGet(1);
      assertTrue(a.scan());
      assertEquals("binh", next(foundA).username(), "lần quét thứ hai thật sự được gửi đi");

      // định dạng gói trả lời đúng từng ký tự, gửi Unicast về đúng IP:port nguồn
      try (DatagramSocket c = new DatagramSocket(0)) {
        c.setSoTimeout(5_000);
        raw(c, dB, "DISCOVER_CHAT|carol|45555");
        DatagramPacket in = new DatagramPacket(new byte[256], 256);
        c.receive(in);
        assertEquals("CHAT_PEER|binh|" + udpB, new String(in.getData(), 0, in.getLength(), StandardCharsets.UTF_8));

        // gói giống hệt của chính B (cùng IP cục bộ + cùng localUdpPort) và gói rác → không được trả lời
        c.setSoTimeout(500);
        raw(c, dB, "DISCOVER_CHAT|binh|" + udpB);
        raw(c, dB, "rac rưởi");
        raw(c, dB, "DISCOVER_CHAT|x|99999999");
        raw(c, dB, "DISCOVER_CHAT||1234");
        assertThrows(SocketTimeoutException.class, () -> c.receive(new DatagramPacket(new byte[256], 256)));
      }
    }
  }

  @Test
  void discoveryFallsBackToRandomPortWhenBusyAndClosesCleanly() throws Exception {
    int busy = freeUdpPort();
    try (DatagramSocket blocker = new DatagramSocket(busy)) { // cổng "7000" đã bị client khác chiếm
      UdpLanDiscovery d = new UdpLanDiscovery("an", 6001, busy, p -> {});
      d.start();
      assertTrue(d.isFallback());
      assertNotEquals(busy, d.boundPort());
      assertTrue(d.statusText().contains(String.valueOf(busy)));
      assertTrue(d.scan(), "vẫn quét được ở cổng dự phòng");
      int port = d.boundPort();
      d.close();
      d.close(); // idempotent
      try (DatagramSocket reuse = new DatagramSocket(port)) { // đã nhả cổng
        assertEquals(port, reuse.getLocalPort());
      }
    }
  }

  // ===================================================================== 2. P2P (Chương 8)

  @Test
  void p2pTwoWayEmojiSeqLossReorderAndClockSkew() throws Exception {
    int pa = freeUdpPort(), pb = freeUdpPort();
    BlockingQueue<UdpP2pChat.Incoming> qa = new LinkedBlockingQueue<>();
    BlockingQueue<UdpP2pChat.Incoming> qb = new LinkedBlockingQueue<>();
    InetSocketAddress toA = new InetSocketAddress("127.0.0.1", pa);
    InetSocketAddress toB = new InetSocketAddress("127.0.0.1", pb);
    try (UdpP2pChat a = UdpP2pChat.open("an", pa, qa::add);
        UdpP2pChat b = UdpP2pChat.open("binh", pb, qb::add);
        DatagramSocket rawPeer = new DatagramSocket(0)) {
      assertEquals(pa, a.localPort());
      // 2 chiều, UTF-8 + Emoji 4-byte, seq tăng dần theo từng peer đích
      assertEquals(1L, a.send(toB, "Chào Bình 😂🔥").get(5, TimeUnit.SECONDS));
      assertEquals(2L, a.send(toB, "tin thứ hai ❤️").get(5, TimeUnit.SECONDS));
      assertEquals(1L, b.send(toA, "Ok An 👍 tiếng Việt có dấu").get(5, TimeUnit.SECONDS));
      UdpP2pChat.Incoming i1 = next(qb);
      UdpP2pChat.Incoming i2 = next(qb);
      UdpP2pChat.Incoming r1 = next(qa);
      assertEquals("Chào Bình 😂🔥", i1.content());
      assertEquals("an", i1.sender());
      assertEquals(1, i1.seq());
      assertEquals(pa, i1.from().getPort());
      assertEquals("tin thứ hai ❤️", i2.content());
      assertEquals(2, i2.seq());
      assertEquals(0, i2.lost());
      assertFalse(i2.outOfOrder());
      assertFalse(i1.clockSkew());
      assertEquals("Ok An 👍 tiếng Việt có dấu", r1.content());
      assertEquals("binh", r1.sender());
      assertEquals(1, r1.seq());
      assertEquals(1L, a.send(new InetSocketAddress("127.0.0.1", rawPeer.getLocalPort()), "peer khác").get(5, TimeUnit.SECONDS), "seq đếm riêng cho từng peer đích");

      // mất gói / đảo thứ tự / trùng: peer thô gửi seq 1, 4, 3, 4, 5
      long t = System.currentTimeMillis();
      for (long seq : new long[] {1, 4, 3, 4, 5}) raw(rawPeer, pb, p2pJson(seq, t));
      UdpP2pChat.Incoming s1 = next(qb), s4 = next(qb), s3 = next(qb), dup = next(qb), s5 = next(qb);
      assertEquals(0, s1.lost());
      assertEquals(2, s4.lost(), "thiếu seq 2 và 3");
      assertFalse(s4.outOfOrder());
      assertTrue(s3.outOfOrder(), "seq 3 đến sau seq 4");
      assertTrue(dup.outOfOrder(), "seq 4 bị trùng");
      assertEquals(0, s5.lost());
      assertFalse(s5.outOfOrder());

      // lệch đồng hồ > 60 s (cả quá khứ lẫn tương lai) → hiển thị theo giờ nhận cục bộ
      raw(rawPeer, pb, p2pJson(6, t - 120_000));
      raw(rawPeer, pb, p2pJson(7, t + 120_000));
      raw(rawPeer, pb, p2pJson(8, t - 30_000));
      UdpP2pChat.Incoming past = next(qb), future = next(qb), ok = next(qb);
      assertTrue(past.clockSkew());
      assertEquals(past.receivedAtMs(), past.displayTimeMs());
      assertTrue(future.clockSkew());
      assertFalse(ok.clockSkew());
      assertEquals(ok.sentTimeMs(), ok.displayTimeMs());

      // gói rác / sai type / thiếu trường không làm sập luồng nhận
      raw(rawPeer, pb, "không phải json");
      raw(rawPeer, pb, "{\"type\":\"KHAC\",\"content\":\"x\",\"seq\":1}");
      raw(rawPeer, pb, "{\"type\":\"UDP_P2P\",\"seq\":1}");
      raw(rawPeer, pb, p2pJson(9, t));
      assertEquals(9, next(qb).seq());
      assertTrue(qb.isEmpty());

      // tin rỗng / quá dài bị từ chối ở phía gửi
      assertThrows(Exception.class, () -> a.send(toB, " ").get(2, TimeUnit.SECONDS));
      assertThrows(Exception.class, () -> a.send(toB, "x".repeat(UdpP2pChat.MAX_CONTENT_CHARS + 1)).get(2, TimeUnit.SECONDS));
    }
    // đóng sạch: cổng được nhả
    try (DatagramSocket reuse = new DatagramSocket(pa)) {
      assertEquals(pa, reuse.getLocalPort());
    }
  }

  @Test
  void p2pAutoPicksPortInRangeAndCloseIsIdempotent() throws Exception {
    UdpP2pChat c = UdpP2pChat.open("an", 0, x -> {});
    int port = c.localPort();
    assertTrue(port >= UdpP2pChat.PORT_MIN && port <= UdpP2pChat.PORT_MAX, "port=" + port);
    UdpP2pChat second = UdpP2pChat.open("binh", 0, x -> {});
    assertNotEquals(port, second.localPort());
    c.close();
    c.close();
    second.close();
    try (DatagramSocket reuse = new DatagramSocket(port)) {
      assertEquals(port, reuse.getLocalPort());
    }
  }

  // ===================================================================== 3. Multicast (Chương 10)

  @Test
  void multicastOnlyJoinedMembersReceiveAndSocketsAreReleased() throws Exception {
    int port = freeUdpPort();
    String group = "239.1.2.3";
    BlockingQueue<UdpMulticastRoom.Incoming> qa = new LinkedBlockingQueue<>(), qb = new LinkedBlockingQueue<>(), qc = new LinkedBlockingQueue<>();
    UdpMulticastRoom a = new UdpMulticastRoom("an", qa::add);
    UdpMulticastRoom b = new UdpMulticastRoom("binh", qb::add);
    UdpMulticastRoom c = new UdpMulticastRoom("chi", qc::add); // không bao giờ join
    try {
      a.join(group, port);
      b.join(group, port);
      assertTrue(a.isJoined() && b.isJoined() && !c.isJoined());
      assertTrue(a.describe().startsWith(group + ":" + port));

      a.send("Xin chào nhóm 😂 ❤️").get(5, TimeUnit.SECONDS);
      UdpMulticastRoom.Incoming got = next(qb);
      assertEquals("an", got.sender());
      assertEquals("Xin chào nhóm 😂 ❤️", got.content());
      assertFalse(got.clockSkew());
      assertNull(qc.poll(700, TimeUnit.MILLISECONDS), "peer không join thì không nhận được");
      assertNull(qa.poll(300, TimeUnit.MILLISECONDS), "không nghe lại chính gói của mình");

      // chiều ngược lại
      b.send("Bình trả lời").get(5, TimeUnit.SECONDS);
      assertEquals("Bình trả lời", next(qa).content());

      // rời nhóm rồi thì không nhận nữa; leave nhiều lần không lỗi; vào lại nhận bình thường
      b.leave();
      b.leave();
      assertFalse(b.isJoined());
      a.send("sau khi Bình rời").get(5, TimeUnit.SECONDS);
      assertNull(qb.poll(700, TimeUnit.MILLISECONDS));
      assertThrows(Exception.class, () -> b.send("x").get(2, TimeUnit.SECONDS)); // chưa join thì không gửi được
      b.join(group, port);
      a.send("Bình quay lại").get(5, TimeUnit.SECONDS);
      assertEquals("Bình quay lại", next(qb).content());

      // địa chỉ không hợp lệ bị từ chối trước khi mở socket
      assertThrows(IllegalArgumentException.class, () -> c.join("10.0.0.1", port));
      assertThrows(IllegalArgumentException.class, () -> c.join("khong-phai-ip", port));
      assertThrows(IllegalArgumentException.class, () -> c.join("239.1.2.3", 70_000));
      assertThrows(IllegalStateException.class, () -> a.join(group, port));
      assertFalse(c.isJoined());
    } finally {
      a.close();
      b.close();
      c.close();
    }
    try (DatagramSocket reuse = new DatagramSocket(port)) { // bind độc quyền thành công ⇒ không còn socket multicast nào giữ cổng
      assertEquals(port, reuse.getLocalPort());
    }
  }

  @Test
  void multicastClockSkewIsFlagged() throws Exception {
    int port = freeUdpPort();
    BlockingQueue<UdpMulticastRoom.Incoming> q = new LinkedBlockingQueue<>();
    try (UdpMulticastRoom r = new UdpMulticastRoom("an", q::add);
        java.net.MulticastSocket sender = new java.net.MulticastSocket(0)) {
      r.join("239.1.2.4", port);
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("type", "UDP_MULTICAST");
      m.put("room", "239.1.2.4:" + port);
      m.put("sender", "xa");
      m.put("content", "lệch giờ");
      m.put("sentTimeMs", System.currentTimeMillis() - 300_000);
      byte[] d = JsonUtil.toJson(m).getBytes(StandardCharsets.UTF_8);
      sender.setTimeToLive(1);
      sender.setNetworkInterface(UdpMulticastRoom.pickInterface());
      sender.send(new DatagramPacket(d, d.length, new InetSocketAddress("239.1.2.4", port)));
      UdpMulticastRoom.Incoming in = next(q);
      assertTrue(in.clockSkew());
      assertEquals(in.receivedAtMs(), in.displayTimeMs());
    }
  }
}
