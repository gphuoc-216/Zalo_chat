package com.zalochat.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.media.ClientMediaException;
import com.zalochat.client.media.ScreenShareManager;
import com.zalochat.client.media.VoiceCallManager;
import com.zalochat.client.network.TlsBinaryClient;
import com.zalochat.server.network.BinaryMediaServer;
import com.zalochat.server.network.ControlServer;
import com.zalochat.server.service.MediaService;
import com.zalochat.server.service.ScreenShareService;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.PacketType;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.sound.sampled.LineUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Phiên 2: báo hiệu cuộc gọi (Port 5000) + thoại UDP thật; chia sẻ màn hình (báo hiệu Port 5000 + khung JPEG Port 5001). Không cần micro/màn hình thật. */
class CallAndScreenShareIntegrationTest extends ChatTestBase {

  static MediaService media;
  static BinaryMediaServer bin;
  static ControlServer ctl;
  static Path storage;

  @BeforeAll
  static void startAll() throws Exception {
    storage = Files.createTempDirectory("zalochat-call-test");
    media = new MediaService(pool, SECRET, storage);
    bin = new BinaryMediaServer(sslContext, 0, media);
    bin.start();
    ctl = new ControlServer(sslContext, 0, pool, mail, SECRET, media);
    ctl.start();
    servers.add(ctl);
  }

  @AfterAll
  static void stopAll() throws Exception {
    if (bin != null) bin.close();
    if (media != null) media.close();
    if (storage != null) {
      try (Stream<Path> w = Files.walk(storage)) {
        w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  // ------------------------------------------------------------------ helpers

  static TestClient loginOn(User u) throws Exception {
    return login(u, ctl);
  }

  static Map<String, Object> invite(String callId, Long conv, long callee, int udpPort) {
    Map<String, Object> m = new HashMap<>();
    m.put("callId", callId);
    m.put("conversationId", conv);
    m.put("calleeId", callee);
    m.put("callerUdpPort", udpPort);
    return m;
  }

  static void waitUntil(java.util.function.BooleanSupplier cond, String what) throws Exception {
    long end = System.currentTimeMillis() + 10_000;
    while (!cond.getAsBoolean()) {
      if (System.currentTimeMillis() > end) fail("Hết thời gian chờ: " + what);
      Thread.sleep(20);
    }
  }

  static String token(TestClient c) throws Exception {
    return expect(PacketType.TOKEN_REFRESH_RESULT, c.call(PacketType.TOKEN_REFRESH_REQUEST, Map.of())).payload().get("transferToken").asText();
  }

  static TlsBinaryClient binary(TestClient c) {
    return new TlsBinaryClient("localhost", bin.getPort(), TestTls.CLIENT_CRT, forceRefresh -> token(c));
  }

  static void assertMedia(String code, org.junit.jupiter.api.function.Executable action) {
    ClientMediaException e = assertThrows(ClientMediaException.class, action);
    assertEquals(code, e.code);
  }

  /** Micro giả: mỗi khung 640 byte = [int đếm | marker | ...], đúng nhịp 20 ms. Loa giả: gom lại các khung đã phát. */
  static final class FakeDevices implements VoiceCallManager.Devices {
    final byte marker;
    final LinkedBlockingQueue<byte[]> played = new LinkedBlockingQueue<>();

    FakeDevices(int marker) {
      this.marker = (byte) marker;
    }

    @Override
    public VoiceCallManager.Mic openMic() {
      return new VoiceCallManager.Mic() {
        int n;

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
          try {
            Thread.sleep(20);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
          }
          java.util.Arrays.fill(b, off, off + len, (byte) 0);
          ByteBuffer.wrap(b, off, 4).putInt(n++);
          b[off + 4] = marker;
          return len;
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public VoiceCallManager.Speaker openSpeaker() {
      return new VoiceCallManager.Speaker() {
        @Override
        public void write(byte[] b, int off, int len) {
          played.add(java.util.Arrays.copyOfRange(b, off, off + len));
        }

        @Override
        public void close() {}
      };
    }
  }

  // ============================================================ 1. Gọi thoại

  @Test
  void call_invite_accept_twoWayUdpAudio_end_busy() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi"), dung = newUser("Dung");
    TestClient a = loginOn(an), b = loginOn(binh), c = loginOn(chi);
    FakeDevices da = new FakeDevices(0x0A), db = new FakeDevices(0x0B);
    List<String> errors = Collections.synchronizedList(new ArrayList<>());
    VoiceCallManager ma = new VoiceCallManager(da, errors::add), mb = new VoiceCallManager(db, errors::add);
    int pa = ma.open(), pb = mb.open();
    assertNotEquals(pa, pb, "DatagramSocket(0): hai client cùng máy có hai cổng khác nhau");

    String callId = uuid();
    JsonNode ringing = expect(PacketType.CALL_INVITE, a.call(PacketType.CALL_INVITE, invite(callId, null, b.userId, pa))).payload();
    assertEquals(callId, ringing.get("callId").asText());
    assertEquals("RINGING", ringing.get("state").asText());
    JsonNode incoming = expect(PacketType.CALL_INCOMING, b.awaitPush(PacketType.CALL_INCOMING)).payload();
    assertEquals(callId, incoming.get("callId").asText());
    assertEquals(a.userId, incoming.get("caller").get("userId").asLong());
    assertEquals("An", incoming.get("caller").get("displayName").asText());
    assertEquals(pa, incoming.get("callerUdpPort").asInt());
    assertFalse(incoming.get("callerIp").asText().isBlank());
    assertFalse(incoming.path("video").asBoolean(false), "mặc định gọi thoại video=false");

    // đang đổ chuông: người khác gọi B → BUSY; gọi người offline → BUSY/OFFLINE; người lạ không nghe máy hộ được
    JsonNode busy = expect(PacketType.CALL_BUSY, c.call(PacketType.CALL_INVITE, invite(uuid(), null, b.userId, 40_000))).payload();
    assertEquals("BUSY", busy.get("reason").asText());
    assertEquals("OFFLINE", expect(PacketType.CALL_BUSY, c.call(PacketType.CALL_INVITE, invite(uuid(), null, dung.id(), 40_000))).payload().get("reason").asText());
    expectError(ErrorCode.ERR_CHAT_003, c.call(PacketType.CALL_ACCEPT, Map.of("callId", callId, "calleeUdpPort", 40_000)));
    expect(PacketType.CALL_BUSY, a.call(PacketType.CALL_INVITE, invite(uuid(), null, c.userId, pa))); // người gọi đang trong cuộc gọi

    JsonNode active = expect(PacketType.CALL_ACCEPT, b.call(PacketType.CALL_ACCEPT, Map.of("callId", callId, "calleeUdpPort", pb))).payload();
    assertEquals("ACTIVE", active.get("state").asText());
    JsonNode accepted = expect(PacketType.CALL_ACCEPT, a.awaitPush(PacketType.CALL_ACCEPT)).payload();
    assertEquals(callId, accepted.get("callId").asText());
    assertEquals(pb, accepted.get("calleeUdpPort").asInt());
    assertEquals(b.userId, accepted.get("calleeId").asLong());

    assertTrue(ma.start(accepted.get("calleeIp").asText(), pb));
    assertTrue(mb.start(incoming.get("callerIp").asText(), pa));
    waitUntil(() -> da.played.size() >= 15 && db.played.size() >= 15, "mỗi bên nhận >= 15 khung âm thanh");

    for (var side : List.of(Map.entry(da, (byte) 0x0B), Map.entry(db, (byte) 0x0A))) { // A nghe B (marker 0B), B nghe A (marker 0A)
      int prev = -1;
      for (byte[] f : side.getKey().played) {
        assertEquals(VoiceCallManager.FRAME_BYTES, f.length);
        assertEquals(side.getValue().byteValue(), f[4], "đúng nguồn âm thanh của đối phương");
        int n = ByteBuffer.wrap(f, 0, 4).getInt();
        assertTrue(n > prev, "seq phải tăng dần, không đảo");
        prev = n;
      }
    }
    assertTrue(ma.framesReceived() >= 15 && mb.framesReceived() >= 15);
    ma.setMuted(true);
    Thread.sleep(60); // một khung đang dở có thể vẫn kịp gửi
    long sentWhileMuted = ma.framesSent();
    Thread.sleep(150);
    assertEquals(sentWhileMuted, ma.framesSent(), "tắt micro thì không gửi gói");
    ma.setMuted(false);

    a.send(PacketType.CALL_END, Map.of("callId", callId));
    JsonNode ended = expect(PacketType.CALL_END, b.awaitPush(PacketType.CALL_END)).payload();
    assertEquals(callId, ended.get("callId").asText());
    assertEquals("HANGUP", ended.get("reason").asText());
    ma.close();
    mb.close();
    ma.close(); // idempotent
    long afterClose = ma.framesSent();
    Thread.sleep(100);
    assertEquals(afterClose, ma.framesSent(), "đóng xong không còn gửi UDP");
    assertTrue(errors.isEmpty(), errors.toString());

    // B rảnh trở lại: C gọi được; B từ chối → C nhận CALL_REJECT
    String call2 = uuid();
    expect(PacketType.CALL_INVITE, c.call(PacketType.CALL_INVITE, invite(call2, null, b.userId, 41_000)));
    b.awaitPush(PacketType.CALL_INCOMING);
    b.send(PacketType.CALL_REJECT, Map.of("callId", call2));
    assertEquals(call2, expect(PacketType.CALL_REJECT, c.awaitPush(PacketType.CALL_REJECT)).payload().get("callId").asText());

    // người gọi cúp khi đang đổ chuông → người nhận nhận CALL_END; mất kết nối giữa cuộc gọi → đối phương nhận CALL_END DISCONNECTED
    String call3 = uuid();
    expect(PacketType.CALL_INVITE, c.call(PacketType.CALL_INVITE, invite(call3, null, b.userId, 41_000)));
    b.awaitPush(PacketType.CALL_INCOMING);
    c.send(PacketType.CALL_END, Map.of("callId", call3));
    assertEquals("HANGUP", expect(PacketType.CALL_END, b.awaitPush(PacketType.CALL_END)).payload().get("reason").asText());

    String call4 = uuid();
    expect(PacketType.CALL_INVITE, c.call(PacketType.CALL_INVITE, invite(call4, null, b.userId, 41_000)));
    b.awaitPush(PacketType.CALL_INCOMING);
    expect(PacketType.CALL_ACCEPT, b.call(PacketType.CALL_ACCEPT, Map.of("callId", call4, "calleeUdpPort", 41_001)));
    c.close();
    assertEquals("DISCONNECTED", expect(PacketType.CALL_END, b.awaitPush(PacketType.CALL_END)).payload().get("reason").asText());
  }

  @Test
  void call_invalidRequests() throws Exception {
    User an = newUser("An"), binh = newUser("Binh");
    TestClient a = loginOn(an), b = loginOn(binh);
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.CALL_INVITE, invite(uuid(), null, a.userId, 40_000))); // tự gọi mình
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.CALL_INVITE, invite("khong-phai-uuid", null, b.userId, 40_000)));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.CALL_INVITE, invite(uuid(), null, b.userId, 0)));
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.CALL_INVITE, invite(uuid(), null, b.userId, 70_000)));
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.CALL_INVITE, invite(uuid(), null, 999_999_999L, 40_000)));
    long conv = sendP2p(a, b.userId, "hi").get("conversationId").asLong();
    User chi = newUser("Chi");
    TestClient c = loginOn(chi);
    expectError(ErrorCode.ERR_CHAT_001, c.call(PacketType.CALL_INVITE, invite(uuid(), conv, b.userId, 40_000))); // C không thuộc hội thoại này
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.CALL_ACCEPT, Map.of("callId", uuid(), "calleeUdpPort", 40_000)));
    TestClient anon = new TestClient(ctl.getPort());
    open.add(anon);
    expectError(ErrorCode.ERR_AUTH_001, anon.call(PacketType.CALL_INVITE, invite(uuid(), null, b.userId, 40_000)));
  }

  @Test
  void call_videoFlagPropagatedInIncoming() throws Exception {
    User an = newUser("An"), binh = newUser("Binh");
    TestClient a = loginOn(an), b = loginOn(binh);
    String callId = uuid();
    Map<String, Object> req = invite(callId, null, b.userId, 42_000);
    req.put("video", true);
    assertEquals("RINGING", expect(PacketType.CALL_INVITE, a.call(PacketType.CALL_INVITE, req)).payload().get("state").asText());
    JsonNode incoming = expect(PacketType.CALL_INCOMING, b.awaitPush(PacketType.CALL_INCOMING)).payload();
    assertEquals(callId, incoming.get("callId").asText());
    assertTrue(incoming.get("video").asBoolean(), "CALL_INCOMING phải truyền cờ video=true");
    a.send(PacketType.CALL_END, Map.of("callId", callId));
    expect(PacketType.CALL_END, b.awaitPush(PacketType.CALL_END));
  }

  @Test
  void voice_dropsLateDuplicateAndForeignPackets_andSurvivesNoAudioDevice() throws Exception {
    // 1) gói trễ / trùng / đảo seq và gói lạ bị bỏ qua
    FakeDevices d = new FakeDevices(0x01);
    VoiceCallManager m = new VoiceCallManager(d, msg -> fail(msg));
    int port = m.open();
    try (DatagramSocket raw = new DatagramSocket(0)) {
      assertTrue(m.start("127.0.0.1", raw.getLocalPort()));
      InetAddress lo = InetAddress.getByName("127.0.0.1");
      int[][] seqAndMarker = {{100, 1}, {99, 2}, {100, 3}, {101, 4}, {102, 5}, {50, 6}};
      for (int[] sm : seqAndMarker) {
        byte[] pkt = new byte[VoiceCallManager.HEADER_BYTES + VoiceCallManager.FRAME_BYTES];
        ByteBuffer.wrap(pkt).putInt(VoiceCallManager.MAGIC).putInt(sm[0]).putInt(0);
        pkt[VoiceCallManager.HEADER_BYTES] = (byte) sm[1];
        raw.send(new DatagramPacket(pkt, pkt.length, lo, port));
        Thread.sleep(5);
      }
      raw.send(new DatagramPacket(new byte[VoiceCallManager.HEADER_BYTES + VoiceCallManager.FRAME_BYTES], 652, lo, port)); // sai magic
      raw.send(new DatagramPacket(new byte[10], 10, lo, port)); // sai độ dài
      waitUntil(() -> d.played.size() >= 3, "3 khung hợp lệ được phát");
      Thread.sleep(100);
      List<Integer> markers = new ArrayList<>();
      for (byte[] f : d.played) markers.add((int) f[0]);
      assertEquals(List.of(1, 4, 5), markers, "chỉ giữ gói seq mới hơn: 100, 101, 102");
      assertEquals(3, m.framesDropped(), "99 (trễ), 100 (trùng), 50 (cũ)");
    } finally {
      m.close();
    }

    // 2) không có micro/loa: báo lỗi thân thiện đúng 1 lần, tự đóng, không ném ngoại lệ
    List<String> errors = Collections.synchronizedList(new ArrayList<>());
    VoiceCallManager.Devices none = new VoiceCallManager.Devices() {
      @Override
      public VoiceCallManager.Mic openMic() throws LineUnavailableException {
        throw new LineUnavailableException("no mic");
      }

      @Override
      public VoiceCallManager.Speaker openSpeaker() {
        throw new IllegalStateException("không tới đây");
      }
    };
    VoiceCallManager broken = new VoiceCallManager(none, errors::add);
    broken.open();
    assertFalse(broken.start("127.0.0.1", 9));
    assertFalse(broken.start("127.0.0.1", 9));
    assertEquals(1, errors.size());
    assertTrue(errors.get(0).contains("micro"));
    broken.close();
  }

  // ======================================================= 2. Chia sẻ màn hình

  static BufferedImage screen(int w, int h, int shade) {
    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = img.createGraphics();
    try {
      g.setPaint(new java.awt.GradientPaint(0, 0, new Color(shade, 80, 200), w, h, Color.WHITE));
      g.fillRect(0, 0, w, h);
      g.setColor(Color.BLACK);
      g.drawString("ZaloChat screen " + shade, 40, 60);
    } finally {
      g.dispose();
    }
    return img;
  }

  @Test
  void screenShare_signaling_relay_permissions_stop() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi"), dung = newUser("Dung");
    TestClient a = loginOn(an), b = loginOn(binh), c = loginOn(chi), d = loginOn(dung);
    Map<String, Object> gm = new HashMap<>();
    gm.put("name", "Nhom chia se");
    gm.put("memberIds", List.of(b.userId, c.userId));
    long group = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, gm)).payload().get("conversationId").asLong();
    long p2p = sendP2p(a, b.userId, "hi").get("conversationId").asLong();

    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", group))); // người ngoài
    JsonNode st = expect(PacketType.SCREEN_SHARE_STATE, a.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", group))).payload();
    assertTrue(st.get("sharing").asBoolean());
    assertEquals(a.userId, st.get("sharerId").asLong());
    for (TestClient viewer : List.of(b, c)) {
      JsonNode push = expect(PacketType.SCREEN_SHARE_STATE, viewer.awaitPush(PacketType.SCREEN_SHARE_STATE)).payload();
      assertTrue(push.get("sharing").asBoolean());
      assertEquals("An", push.get("sharerName").asText());
    }
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", p2p))); // 1 người chỉ phát 1 nơi
    // B chưa phát: STOP chỉ dừng phiên của chính mình → idempotent, phiên của A vẫn còn
    assertFalse(expect(PacketType.SCREEN_SHARE_STATE, b.call(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", group))).payload().get("sharing").asBoolean());

    TlsBinaryClient ba = binary(a), bb = binary(b), bc = binary(c), bd = binary(d);
    assertMedia("ERR_CHAT_001", () -> bd.openScreenSubscribe(group)); // người ngoài hội thoại không xem được
    assertMedia("ERR_CHAT_001", () -> bd.openScreenPush(group));
    assertMedia("ERR_CHAT_001", () -> bb.openScreenPush(group)); // thành viên nhưng không phải người đang phát
    assertMedia("ERR_CHAT_003", () -> bb.openScreenSubscribe(p2p)); // hội thoại kia không ai chia sẻ
    assertMedia("ERR_MEDIA_003", () -> new TlsBinaryClient("localhost", bin.getPort(), TestTls.CLIENT_CRT, f -> "token-gia").openScreenSubscribe(group));

    try (TlsBinaryClient.ScreenSubscription s1 = bb.openScreenSubscribe(group);
        TlsBinaryClient.ScreenSubscription s2 = bc.openScreenSubscribe(group);
        TlsBinaryClient.ScreenPush push = ba.openScreenPush(group)) {
      assertMedia("ERR_CHAT_002", () -> ba.openScreenPush(group)); // đã có kênh đẩy

      byte[] f1 = ScreenShareManager.encodeJpeg(screen(1600, 900, 30), ScreenShareManager.MAX_WIDTH, ScreenShareManager.JPEG_QUALITY);
      var decoded = ImageIO.read(new ByteArrayInputStream(f1));
      assertEquals(1280, decoded.getWidth(), "thu nhỏ về rộng tối đa 1280");
      assertEquals(720, decoded.getHeight(), "giữ tỷ lệ 16:9");
      assertTrue(f1.length < 300_000, "JPEG q0.60 nhỏ gọn, thực tế " + f1.length);
      push.send(f1);
      assertArrayEquals(f1, s1.readFrame());
      assertArrayEquals(f1, s2.readFrame());
      byte[] f2 = ScreenShareManager.encodeJpeg(screen(800, 600, 200), ScreenShareManager.MAX_WIDTH, ScreenShareManager.JPEG_QUALITY);
      push.send(f2);
      assertArrayEquals(f2, s1.readFrame(), "đúng từng byte ảnh");
      assertArrayEquals(f2, s2.readFrame());

      expect(PacketType.SCREEN_SHARE_STATE, a.call(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", group)));
      assertFalse(b.awaitPush(PacketType.SCREEN_SHARE_STATE).payload().get("sharing").asBoolean());
      assertNull(s1.readFrame(), "dừng chia sẻ → người xem nhận kết thúc");
      assertNull(s2.readFrame());
    }
    assertFalse(expect(PacketType.SCREEN_SHARE_STATE, a.call(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", group))).payload().get("sharing").asBoolean()); // idempotent
    assertMedia("ERR_CHAT_003", () -> bb.openScreenSubscribe(group)); // phiên đã dọn sạch
    assertMedia("ERR_CHAT_001", () -> ba.openScreenPush(group));

    // ScreenShareManager thật với nguồn ảnh tổng hợp (headless); người phát đổi sang B
    expect(PacketType.SCREEN_SHARE_STATE, b.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", group)));
    List<String> errors = Collections.synchronizedList(new ArrayList<>());
    try (TlsBinaryClient.ScreenSubscription viewer = ba.openScreenSubscribe(group)) {
      int[] n = {0};
      ScreenShareManager mgr = new ScreenShareManager(bb.openScreenPush(group), () -> screen(1920, 1080, 20 + (n[0]++ % 200)), errors::add);
      mgr.start();
      long t0 = System.currentTimeMillis();
      for (int i = 0; i < 3; i++) {
        byte[] f = viewer.readFrame();
        assertNotNull(f);
        assertEquals(1280, ImageIO.read(new ByteArrayInputStream(f)).getWidth());
      }
      assertTrue(System.currentTimeMillis() - t0 >= 2 * ScreenShareManager.FRAME_INTERVAL_MS - 40, "đúng nhịp ~6 FPS");
      mgr.close();
      mgr.close(); // idempotent
      assertNull(viewer.readFrame(), "người phát đóng kênh → phiên dừng");
    }
    assertTrue(errors.isEmpty(), errors.toString());

    // người phát mất kết nối điều khiển → phiên tự dọn và báo cho thành viên còn lại
    expect(PacketType.SCREEN_SHARE_STATE, c.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", group)));
    c.close();
    JsonNode off;
    do { // bỏ qua các bản tin STATE cũ còn trong hàng đợi của A
      off = a.awaitPush(PacketType.SCREEN_SHARE_STATE).payload();
    } while (off.get("sharing").asBoolean() || off.get("sharerId").asLong() != c.userId);
    assertMedia("ERR_CHAT_003", () -> bb.openScreenSubscribe(group));
  }

  @Test
  void subscriber_latestFrameWins_queueOfTwo() throws Exception {
    ScreenShareService.Subscriber s = new ScreenShareService.Subscriber();
    for (int i = 1; i <= 5; i++) s.offer(new byte[] {(byte) i});
    assertEquals(2, s.queued(), "hàng đợi tối đa 2 khung");
    assertArrayEquals(new byte[] {4}, s.next(100));
    assertArrayEquals(new byte[] {5}, s.next(100));
    assertNull(s.next(20));
    s.close();
    assertSame(ScreenShareService.Subscriber.END, s.next(100));
    s.offer(new byte[] {9});
    assertNull(s.next(20), "đã đóng thì không nhận thêm khung");
  }

  // ======================================================== 3. Phòng họp (nhiều người)

  @Test
  void screenShare_multipleSharersAtOnce_subscribeBySharer() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi");
    TestClient a = loginOn(an), b = loginOn(binh), c = loginOn(chi);
    Map<String, Object> gm = new HashMap<>();
    gm.put("name", "Phong hop");
    gm.put("memberIds", List.of(b.userId, c.userId));
    long group = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, gm)).payload().get("conversationId").asLong();

    expect(PacketType.SCREEN_SHARE_STATE, a.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", group)));
    expect(PacketType.SCREEN_SHARE_STATE, b.call(PacketType.SCREEN_SHARE_START, Map.of("conversationId", group))); // cùng lúc với A
    TlsBinaryClient ba = binary(a), bb = binary(b), bc = binary(c);
    try (TlsBinaryClient.ScreenPush pa = ba.openScreenPush(group);
        TlsBinaryClient.ScreenPush pb = bb.openScreenPush(group);
        TlsBinaryClient.ScreenSubscription seeA = bc.openScreenSubscribe(group, a.userId);
        TlsBinaryClient.ScreenSubscription seeB = bc.openScreenSubscribe(group, b.userId)) {
      assertMedia("ERR_CHAT_003", () -> bc.openScreenSubscribe(group, c.userId)); // C không chia sẻ
      byte[] fa = ScreenShareManager.encodeJpeg(screen(640, 360, 10), ScreenShareManager.MAX_WIDTH, ScreenShareManager.JPEG_QUALITY);
      byte[] fb = ScreenShareManager.encodeJpeg(screen(640, 360, 220), ScreenShareManager.MAX_WIDTH, ScreenShareManager.JPEG_QUALITY);
      pa.send(fa);
      pb.send(fb);
      assertArrayEquals(fa, seeA.readFrame(), "kênh xem A chỉ nhận khung của A");
      assertArrayEquals(fb, seeB.readFrame(), "kênh xem B chỉ nhận khung của B");

      expect(PacketType.SCREEN_SHARE_STATE, b.call(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", group)));
      assertNull(seeB.readFrame(), "B dừng → chỉ kênh xem B kết thúc");
      pa.send(fb);
      assertArrayEquals(fb, seeA.readFrame(), "phiên của A không bị ảnh hưởng");
    }
  }

  @Test
  void groupCall_join_state_mesh_audio_leave_disconnect() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi"), dung = newUser("Dung");
    TestClient a = loginOn(an), b = loginOn(binh), c = loginOn(chi), d = loginOn(dung);
    Map<String, Object> gm = new HashMap<>();
    gm.put("name", "Hop nhom");
    gm.put("memberIds", List.of(b.userId, c.userId));
    long group = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, gm)).payload().get("conversationId").asLong();

    expectError(ErrorCode.ERR_CHAT_001, d.call(PacketType.GROUP_CALL_JOIN, Map.of("conversationId", group, "udpPort", 40_000))); // người ngoài
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.GROUP_CALL_JOIN, Map.of("conversationId", group, "udpPort", 0)));

    FakeDevices da = new FakeDevices(0x0A), db = new FakeDevices(0x0B), dc = new FakeDevices(0x0C);
    List<String> errors = Collections.synchronizedList(new ArrayList<>());
    try (VoiceCallManager ma = new VoiceCallManager(da, errors::add);
        VoiceCallManager mb = new VoiceCallManager(db, errors::add);
        VoiceCallManager mc = new VoiceCallManager(dc, errors::add)) {
      JsonNode s1 = expect(PacketType.GROUP_CALL_STATE, a.call(PacketType.GROUP_CALL_JOIN, Map.of("conversationId", group, "udpPort", ma.open()))).payload();
      assertEquals(1, s1.get("participants").size());
      assertEquals(1, b.awaitPush(PacketType.GROUP_CALL_STATE).payload().get("participants").size(), "thành viên chưa vào cũng thấy phòng đang họp");
      ma.start(peers(s1, a.userId));

      JsonNode s2 = expect(PacketType.GROUP_CALL_STATE, b.call(PacketType.GROUP_CALL_JOIN, Map.of("conversationId", group, "udpPort", mb.open()))).payload();
      mb.start(peers(s2, b.userId));
      ma.setPeers(peers(a.awaitPush(PacketType.GROUP_CALL_STATE).payload(), a.userId));
      JsonNode s3 = expect(PacketType.GROUP_CALL_STATE, c.call(PacketType.GROUP_CALL_JOIN, Map.of("conversationId", group, "udpPort", mc.open()))).payload();
      assertEquals(3, s3.get("participants").size());
      mc.start(peers(s3, c.userId));
      ma.setPeers(peers(a.awaitPush(PacketType.GROUP_CALL_STATE).payload(), a.userId));
      JsonNode bState;
      do { // B đã nhận STATE lúc A vào trước khi B tham gia: lấy bản mới nhất có đủ 3 người
        bState = b.awaitPush(PacketType.GROUP_CALL_STATE).payload();
      } while (bState.get("participants").size() < 3);
      mb.setPeers(peers(bState, b.userId));

      expect(PacketType.CALL_BUSY, a.call(PacketType.CALL_INVITE, invite(uuid(), null, d.userId, 40_000))); // đang họp → bận với gọi 1-1
      // C nghe được cả A và B: tiếng được trộn nên mỗi khung phát ra có marker A + B cộng lại
      waitUntil(() -> dc.played.stream().anyMatch(f -> f[4] == (byte) (0x0A + 0x0B)), "C nghe trộn tiếng A + B");
      waitUntil(() -> da.played.stream().anyMatch(f -> f[4] == (byte) (0x0B + 0x0C)), "A nghe trộn tiếng B + C");

      JsonNode afterLeave = expect(PacketType.GROUP_CALL_STATE, b.call(PacketType.GROUP_CALL_LEAVE, Map.of("conversationId", group))).payload();
      assertEquals(2, afterLeave.get("participants").size());
      c.close(); // mất kết nối → tự rời phòng
      JsonNode last;
      do {
        last = a.awaitPush(PacketType.GROUP_CALL_STATE).payload();
      } while (last.get("participants").size() != 1);
      assertEquals(a.userId, last.get("participants").get(0).get("userId").asLong());
      expect(PacketType.GROUP_CALL_STATE, a.call(PacketType.GROUP_CALL_LEAVE, Map.of("conversationId", group)));
    }
    assertTrue(errors.isEmpty(), errors.toString());
  }

  static List<java.net.InetSocketAddress> peers(JsonNode state, long me) {
    List<java.net.InetSocketAddress> out = new ArrayList<>();
    for (JsonNode p : state.get("participants")) {
      if (p.get("userId").asLong() != me) out.add(new java.net.InetSocketAddress(p.get("ip").asText(), p.get("udpPort").asInt()));
    }
    return out;
  }

  @Test
  void videoCall_jpegFramesTravelOverSameUdpSocketAsVoice() throws Exception {
    FakeDevices da = new FakeDevices(0x0A), db = new FakeDevices(0x0B);
    List<String> errors = Collections.synchronizedList(new ArrayList<>());
    try (VoiceCallManager ma = new VoiceCallManager(da, errors::add); VoiceCallManager mb = new VoiceCallManager(db, errors::add)) {
      int pa = ma.open(), pb = mb.open();
      LinkedBlockingQueue<byte[]> gotB = new LinkedBlockingQueue<>();
      mb.setVideoListener(gotB::add);
      assertTrue(ma.start("127.0.0.1", pb));
      assertTrue(mb.start("127.0.0.1", pa));
      byte[] frame = ScreenShareManager.encodeJpeg(screen(320, 240, 90), 320, 0.55f);
      assertTrue(frame.length < 60_000, "khung camera vừa 1 datagram UDP");
      byte[] got = null;
      for (int i = 0; i < 20 && got == null; i++) { // UDP có thể rớt gói: gửi lại vài lần
        ma.sendVideo(frame);
        got = gotB.poll(200, TimeUnit.MILLISECONDS);
      }
      assertArrayEquals(frame, got, "B nhận đúng từng byte khung hình của A");
      waitUntil(() -> !db.played.isEmpty(), "tiếng vẫn chạy song song với hình");
    }
    assertTrue(errors.isEmpty(), errors.toString());
  }
}
