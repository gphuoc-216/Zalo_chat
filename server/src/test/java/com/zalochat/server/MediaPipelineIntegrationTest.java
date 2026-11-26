package com.zalochat.server;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.media.ClientMediaException;
import com.zalochat.client.network.TlsBinaryClient;
import com.zalochat.server.network.BinaryMediaServer;
import com.zalochat.server.network.ControlServer;
import com.zalochat.server.service.MediaService;
import com.zalochat.shared.protocol.BinaryHeader;
import com.zalochat.shared.protocol.BinaryHeader.OpCode;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.HashUtil;
import com.zalochat.shared.util.JsonUtil;
import com.zalochat.shared.util.TimeUtil;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Milestone 5: MySQL + TLS Port 5000 và Port 5001 thật, storage tạm (xóa sạch sau test). */
class MediaPipelineIntegrationTest extends ChatTestBase {

  static MediaService media;
  static BinaryMediaServer bin;
  static ControlServer ctl;
  static Path storage;

  @BeforeAll
  static void startMedia() throws Exception {
    storage = Files.createTempDirectory("zalochat-media-test");
    media = new MediaService(pool, SECRET, storage);
    bin = new BinaryMediaServer(sslContext, 0, media);
    bin.start();
    ctl = new ControlServer(sslContext, 0, pool, mail, SECRET, media);
    ctl.start();
    servers.add(ctl);
  }

  @AfterAll
  static void stopMedia() throws Exception {
    if (bin != null) bin.close();
    if (media != null) media.close();
    if (storage != null) {
      try (Stream<Path> w = Files.walk(storage)) {
        w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  // ------------------------------------------------------------------ raw Port 5001 client

  record Reply(JsonNode json, byte[] body) {
    String status() {
      return json.path("status").asText();
    }

    String code() {
      return json.path("code").asText();
    }
  }

  static SSLSocket binSocket() throws Exception {
    SSLSocket s = (SSLSocket) TestTls.clientContext().getSocketFactory().createSocket("localhost", bin.getPort());
    SSLParameters p = s.getSSLParameters();
    p.setEndpointIdentificationAlgorithm("HTTPS");
    s.setSSLParameters(p);
    s.setSoTimeout(15_000);
    s.startHandshake();
    return s;
  }

  static JsonNode readLine(InputStream in) throws Exception {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    for (int b; (b = in.read()) != -1 && b != '\n'; ) line.write(b);
    return JsonUtil.MAPPER.readTree(line.toString(StandardCharsets.UTF_8));
  }

  static JsonNode upload(String token, String attId, byte[] data) throws Exception {
    try (SSLSocket s = binSocket()) {
      OutputStream out = s.getOutputStream();
      Map<String, Object> h = new HashMap<>();
      h.put("transferToken", token);
      h.put("attachmentId", attId);
      h.put("fileSize", data.length);
      new BinaryHeader(OpCode.UPLOAD, JsonUtil.toTree(h)).writeTo(out);
      out.write(data);
      out.flush();
      return readLine(new BufferedInputStream(s.getInputStream()));
    }
  }

  static Reply download(String token, String attId, long offset, boolean thumb) throws Exception {
    try (SSLSocket s = binSocket()) {
      Map<String, Object> h = new HashMap<>();
      h.put("transferToken", token);
      h.put("attachmentId", attId);
      h.put("offset", offset);
      new BinaryHeader(thumb ? OpCode.DOWNLOAD_THUMB : OpCode.DOWNLOAD, JsonUtil.toTree(h)).writeTo(s.getOutputStream());
      InputStream in = new BufferedInputStream(s.getInputStream());
      JsonNode j = readLine(in);
      byte[] body = "OK".equals(j.path("status").asText()) ? in.readNBytes((int) j.get("remainingBytes").asLong()) : new byte[0];
      return new Reply(j, body);
    }
  }

  // ---------------------------------------------------------------------- helpers

  static String token(TestClient c) throws Exception {
    return expect(PacketType.TOKEN_REFRESH_RESULT, c.call(PacketType.TOKEN_REFRESH_REQUEST, Map.of())).payload().get("transferToken").asText();
  }

  static byte[] pdfLike(int size, long seed) {
    byte[] d = new byte[size];
    new Random(seed).nextBytes(d);
    byte[] magic = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(magic, 0, d, 0, magic.length);
    return d;
  }

  static Packet init(TestClient c, long conv, String type, String name, String mime, long size, String sha, Integer durationMs) throws Exception {
    Map<String, Object> m = new HashMap<>();
    m.put("conversationId", conv);
    m.put("msgType", type);
    m.put("originalName", name);
    m.put("mimeType", mime);
    m.put("fileSizeBytes", size);
    m.put("sha256", sha);
    m.put("durationMs", durationMs);
    m.put("width", null);
    m.put("height", null);
    return c.call(PacketType.MEDIA_INIT_UPLOAD, m);
  }

  static String grant(TestClient c, long conv, String type, String name, String mime, byte[] data, Integer durationMs) throws Exception {
    Packet g = expect(PacketType.MEDIA_UPLOAD_GRANTED, init(c, conv, type, name, mime, data.length, HashUtil.sha256Hex(data), durationMs));
    assertTrue(g.payload().get("expiresAtMs").asLong() > TimeUtil.nowMs());
    return g.payload().get("attachmentId").asText();
  }

  /** init → upload; trả về JSON UPLOAD_COMPLETE (kèm attachmentId). */
  static JsonNode uploadOk(TestClient c, long conv, String type, String name, String mime, byte[] data, Integer durationMs) throws Exception {
    String id = grant(c, conv, type, name, mime, data, durationMs);
    JsonNode r = upload(token(c), id, data);
    assertEquals("UPLOAD_COMPLETE", r.path("status").asText(), r::toString);
    assertEquals(id, r.get("attachmentId").asText());
    return r;
  }

  static Packet sendMedia(TestClient from, long conv, boolean group, long peer, String type, String attId) throws Exception {
    Map<String, Object> m = group ? groupMsg(uuid(), conv, "") : p2p(uuid(), peer, "");
    m.put("msgType", type);
    m.put("attachmentId", attId);
    return from.call(group ? PacketType.GROUP_MSG_SEND : PacketType.P2P_MSG_SEND, m);
  }

  /** Chờ tin đẩy có attachment (bỏ qua các tin TEXT/SYSTEM đến trước). */
  static JsonNode awaitMedia(TestClient c, PacketType type) {
    for (Packet p; (p = c.awaitPush(type)) != null; ) {
      if (p.payload().hasNonNull("attachment")) return p.payload();
    }
    return fail("không nhận được tin có attachment");
  }

  static long newP2p(TestClient a, long peerId) throws Exception {
    return sendP2p(a, peerId, "xin chao").get("conversationId").asLong();
  }

  static void assertDownloadEquals(String token, String attId, byte[] expected) throws Exception {
    Reply d = download(token, attId, 0, false);
    assertEquals("OK", d.status(), () -> d.json().toString());
    assertEquals(HashUtil.sha256Hex(expected), d.json().get("sha256").asText());
    assertArrayEquals(expected, d.body());
  }

  static byte[] png(int w, int h) throws Exception {
    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
    Graphics2D g = img.createGraphics();
    g.setPaint(new java.awt.GradientPaint(0, 0, Color.RED, w, h, Color.BLUE));
    g.fillRect(0, 0, w, h);
    g.dispose();
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    assertTrue(ImageIO.write(img, "png", o));
    return o.toByteArray();
  }

  static byte[] jpeg(int w, int h) throws Exception {
    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = img.createGraphics();
    g.setPaint(new java.awt.GradientPaint(0, 0, Color.GREEN, w, h, Color.ORANGE));
    g.fillRect(0, 0, w, h);
    g.dispose();
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    assertTrue(ImageIO.write(img, "jpg", o));
    return o.toByteArray();
  }

  // ====================================================================== 1. File + P2P/Group + History

  @Test
  void fileUploadDownloadAndChatHistory() throws Exception {
    User an = newUser("An"), binh = newUser("Binh"), chi = newUser("Chi");
    TestClient a = login(an, ctl), b = login(binh, ctl), c = login(chi, ctl);
    long conv = newP2p(a, binh.id());
    byte[] data = pdfLike(300_123, 1); // > 4 chunk 64 KB, không tròn chunk

    JsonNode up = uploadOk(a, conv, "FILE", "../..\\report final.pdf", "application/pdf", data, null);
    String attId = up.get("attachmentId").asText();
    assertFalse(up.get("hasThumbnail").asBoolean());
    assertEquals(0, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id = ? AND message_id IS NULL AND uploader_id = ?", attId, an.id()) - 1);
    assertEquals("report final.pdf", str("SELECT original_name FROM message_attachments WHERE attachment_id = ?", attId)); // đã bỏ thành phần đường dẫn
    assertTrue(Files.exists(storage.resolve(str("SELECT storage_path FROM message_attachments WHERE attachment_id = ?", attId))));
    assertFalse(Files.exists(media.partFile(attId)), ".part phải được đổi tên (ATOMIC_MOVE)");

    Packet ack = expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "FILE", attId));
    long msgId = ack.payload().get("messageId").asLong();
    JsonNode recv = awaitMedia(b, PacketType.P2P_MSG_RECEIVE);
    JsonNode att = recv.get("attachment");
    assertEquals("FILE", recv.get("msgType").asText());
    assertEquals(attId, att.get("attachmentId").asText());
    assertEquals("report final.pdf", att.get("originalName").asText());
    assertEquals(data.length, att.get("fileSizeBytes").asLong());
    assertEquals(HashUtil.sha256Hex(data), att.get("sha256").asText());
    assertFalse(att.get("hasThumbnail").asBoolean());
    assertEquals(msgId, count("SELECT message_id FROM message_attachments WHERE attachment_id = ?", attId));

    assertDownloadEquals(token(b), attId, data); // người nhận tải về khớp SHA-256
    assertDownloadEquals(token(a), attId, data);

    JsonNode hist = history(b, conv, null, 10);
    JsonNode last = hist.get("messages").get(hist.get("messages").size() - 1);
    assertEquals("FILE", last.get("msgType").asText());
    assertEquals(attId, last.get("attachment").get("attachmentId").asText());

    // Nhóm: An, Bình, Chi
    Packet created = expect(PacketType.GROUP_CREATED, a.call(PacketType.GROUP_CREATE, Map.of("name", "Nhom media", "memberIds", List.of(binh.id(), chi.id()))));
    long gid = created.payload().get("conversationId").asLong();
    byte[] gdata = pdfLike(70_000, 2);
    String gAtt = uploadOk(b, gid, "FILE", "bao-cao.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", gdata, null).get("attachmentId").asText();
    expect(PacketType.MSG_ACK, sendMedia(b, gid, true, 0, "FILE", gAtt));
    assertEquals(gAtt, awaitMedia(c, PacketType.GROUP_MSG_RECEIVE).get("attachment").get("attachmentId").asText());
    assertDownloadEquals(token(c), gAtt, gdata);
    JsonNode gh = history(c, gid, null, 10);
    assertEquals(gAtt, gh.get("messages").get(gh.get("messages").size() - 1).get("attachment").get("attachmentId").asText());
  }

  // ====================================================================== 2. Integrity & security

  @Test
  void integrityAndSecurityGuards() throws Exception {
    User an = newUser("An2"), binh = newUser("Binh2"), eve = newUser("Eve");
    TestClient a = login(an, ctl), b = login(binh, ctl), e = login(eve, ctl);
    long conv = newP2p(a, binh.id());
    String tokA = token(a);

    // (a) sai SHA-256 → ERR_MEDIA_002, .part bị xóa, không có bản ghi
    byte[] good = pdfLike(150_000, 3);
    byte[] bad = good.clone();
    bad[100_000] ^= 0x55;
    String id1 = grant(a, conv, "FILE", "x.pdf", "application/pdf", good, null);
    JsonNode r1 = upload(tokA, id1, bad);
    assertEquals("ERROR", r1.get("status").asText());
    assertEquals("ERR_MEDIA_002", r1.get("code").asText());
    assertFalse(Files.exists(media.partFile(id1)));
    assertEquals(0, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id = ?", id1));
    // slot chỉ dùng được 1 lần
    assertEquals("ERR_MEDIA_004", upload(tokA, id1, good).get("code").asText());

    // (b) đuôi thực thi / blacklist → ERR_MEDIA_001 ngay lúc init
    for (String n : new String[] {"setup.exe", "run.BAT", "x.sh", "y.cmd", "z.msi", "a.png.exe"}) {
      expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "FILE", n, "application/octet-stream", good.length, HashUtil.sha256Hex(good), null));
    }
    // (c) .exe đổi tên .png: qua init nhưng Magic Bytes lộ → ERR_MEDIA_001, .part bị xóa
    byte[] exe = new byte[40_000];
    new Random(4).nextBytes(exe);
    exe[0] = 'M';
    exe[1] = 'Z';
    String id2 = grant(a, conv, "IMAGE", "photo.png", "image/png", exe, null);
    JsonNode r2 = upload(tokA, id2, exe);
    assertEquals("ERR_MEDIA_001", r2.get("code").asText());
    assertFalse(Files.exists(media.partFile(id2)));
    assertEquals(0, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id = ?", id2));
    // FILE dạng thực thi (MZ) đặt tên vô hại cũng bị chặn; MIME ảnh khai cho FILE không lách được kiểm tra loại
    String id3 = grant(a, conv, "FILE", "notes.txt", "text/plain", exe, null);
    assertEquals("ERR_MEDIA_001", upload(tokA, id3, exe).get("code").asText());
    // JPEG giả làm MP4
    byte[] jpg = jpeg(64, 64);
    String id4 = grant(a, conv, "VIDEO", "v.mp4", "video/mp4", jpg, null);
    assertEquals("ERR_MEDIA_001", upload(tokA, id4, jpg).get("code").asText());

    // (d) giới hạn dung lượng + MIME sai + âm thanh quá ngắn
    String sha = HashUtil.sha256Hex(good);
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "FILE", "big.zip", "application/zip", (50L << 20) + 1, sha, null));
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "IMAGE", "big.png", "image/png", (15L << 20) + 1, sha, null));
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "VIDEO", "big.mp4", "video/mp4", (100L << 20) + 1, sha, null));
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "SOUND", "big.wav", "audio/wav", (20L << 20) + 1, sha, 1000));
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "IMAGE", "a.bmp", "image/bmp", 100, sha, null));
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "SOUND", "short.wav", "audio/wav", 100, sha, 100));
    expectError(ErrorCode.ERR_MEDIA_001, init(a, conv, "FILE", "zero.bin", "application/octet-stream", 0, sha, null));
    // người ngoài hội thoại không xin được slot
    expectError(ErrorCode.ERR_CHAT_001, init(e, conv, "FILE", "x.pdf", "application/pdf", good.length, sha, null));

    // (e) transferToken sai / hết hạn / bị sửa → ERR_MEDIA_003 (cả upload lẫn download)
    long now = TimeUtil.nowMs();
    String expiredData = an.id() + "." + (now - 1_000);
    String expired = expiredData + "." + HashUtil.hmacSha256Hex(SECRET, expiredData);
    String validData = an.id() + "." + (now + 60_000);
    String forged = validData + "." + HashUtil.hmacSha256Hex("khac-secret-khac-secret-khac-secret".getBytes(StandardCharsets.UTF_8), validData);
    String tampered = tokA.substring(0, tokA.length() - 1) + (tokA.endsWith("0") ? "1" : "0");
    String id5 = grant(a, conv, "FILE", "t.pdf", "application/pdf", good, null);
    for (String t : new String[] {expired, forged, tampered, "rac.rac.rac", ""}) {
      assertEquals("ERR_MEDIA_003", upload(t, id5, good).get("code").asText(), t);
      assertEquals("ERR_MEDIA_003", download(t, id5, 0, false).code(), t);
    }
    assertEquals("UPLOAD_COMPLETE", upload(tokA, id5, good).get("status").asText(), "slot chưa bị tiêu khi token sai");

    // (f) IDOR: Eve (token hợp lệ, ngoài hội thoại) tải trộm → ERR_CHAT_001; tệp không tồn tại → ERR_MEDIA_004
    expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "FILE", id5));
    String tokE = token(e);
    assertEquals("ERR_CHAT_001", download(tokE, id5, 0, false).code());
    assertEquals("ERR_CHAT_001", download(tokE, id5, 0, true).code());
    assertEquals("ERR_MEDIA_004", download(tokE, uuid(), 0, false).code());
    assertEquals("OK", download(token(b), id5, 0, false).status());
    // tệp chưa gắn tin: chỉ người tải lên đọc được
    String id6 = uploadOk(a, conv, "FILE", "pending.pdf", "application/pdf", good, null).get("attachmentId").asText();
    assertEquals("ERR_CHAT_001", download(token(b), id6, 0, false).code());
    assertEquals("OK", download(tokA, id6, 0, false).status());

    // (g) gắn attachment: không dùng được tệp của người khác, đã dùng, hoặc sai loại
    expectError(ErrorCode.ERR_MEDIA_004, sendMedia(b, conv, false, an.id(), "FILE", id6)); // của An, Bình không được dùng
    expectError(ErrorCode.ERR_MEDIA_004, sendMedia(a, conv, false, binh.id(), "FILE", id5)); // đã gắn vào tin khác
    expectError(ErrorCode.ERR_CHAT_002, sendMedia(a, conv, false, binh.id(), "IMAGE", id6)); // FILE gửi như IMAGE
    expectError(ErrorCode.ERR_MEDIA_004, sendMedia(a, conv, false, binh.id(), "FILE", uuid()));
    Map<String, Object> noAtt = p2p(uuid(), binh.id(), "x");
    noAtt.put("msgType", "FILE");
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.P2P_MSG_SEND, noAtt)); // media phải có attachmentId
    Map<String, Object> textAtt = p2p(uuid(), binh.id(), "x");
    textAtt.put("attachmentId", id6);
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.P2P_MSG_SEND, textAtt)); // TEXT không được kèm attachmentId
  }

  // ====================================================================== 3. Resume download

  @Test
  void resumeDownloadByOffset() throws Exception {
    User an = newUser("An3"), binh = newUser("Binh3");
    TestClient a = login(an, ctl), b = login(binh, ctl);
    long conv = newP2p(a, binh.id());
    byte[] data = pdfLike(400_000, 5);
    String id = uploadOk(a, conv, "FILE", "big.bin", "application/octet-stream", data, null).get("attachmentId").asText();
    expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "FILE", id));
    String tok = token(b);

    Reply first = download(tok, id, 0, false);
    long cut = 170_001; // không tròn chunk: giả lập tải dở dang
    byte[] partial = Arrays.copyOf(first.body(), (int) cut);
    Reply rest = download(tok, id, cut, false);
    assertEquals("OK", rest.status());
    assertEquals(data.length - cut, rest.json().get("remainingBytes").asLong());
    byte[] joined = new byte[data.length];
    System.arraycopy(partial, 0, joined, 0, partial.length);
    System.arraycopy(rest.body(), 0, joined, (int) cut, rest.body().length);
    assertEquals(HashUtil.sha256Hex(data), HashUtil.sha256Hex(joined)); // ghép lại khớp 100% SHA-256 gốc
    assertEquals(rest.json().get("sha256").asText(), HashUtil.sha256Hex(joined));
    // offset == size: không còn gì; offset > size / âm: lỗi tham số
    assertEquals(0, download(tok, id, data.length, false).json().get("remainingBytes").asLong());
    assertEquals("ERR_CHAT_002", download(tok, id, data.length + 1L, false).code());
    assertEquals("ERR_CHAT_002", download(tok, id, -1, false).code());
  }

  // ====================================================================== 4. Image + thumbnail

  @Test
  void imageUploadGeneratesThumbnail() throws Exception {
    User an = newUser("An4"), binh = newUser("Binh4");
    TestClient a = login(an, ctl), b = login(binh, ctl);
    long conv = newP2p(a, binh.id());
    String tokB = token(b);

    byte[] png = png(800, 600);
    byte[] jpg = jpeg(1600, 900);
    for (Object[] c : new Object[][] {{png, "image/png", "anh.png", 800, 600}, {jpg, "image/jpeg", "anh.jpg", 1600, 900}}) {
      byte[] data = (byte[]) c[0];
      JsonNode up = uploadOk(a, conv, "IMAGE", (String) c[2], (String) c[1], data, null);
      assertEquals((int) c[3], up.get("width").asInt());
      assertEquals((int) c[4], up.get("height").asInt());
      assertTrue(up.get("hasThumbnail").asBoolean());
      String id = up.get("attachmentId").asText();
      expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "IMAGE", id));
      JsonNode att = awaitMedia(b, PacketType.P2P_MSG_RECEIVE).get("attachment");
      assertTrue(att.get("hasThumbnail").asBoolean());
      assertEquals((int) c[3], att.get("width").asInt());
      assertEquals((int) c[4], att.get("height").asInt());

      Reply t = download(tokB, id, 0, true); // 0x03 DOWNLOAD_THUMB
      assertEquals("OK", t.status(), () -> t.json().toString());
      assertEquals(HashUtil.sha256Hex(t.body()), t.json().get("sha256").asText());
      BufferedImage th = ImageIO.read(new ByteArrayInputStream(t.body()));
      assertNotNull(th);
      assertEquals(320, Math.max(th.getWidth(), th.getHeight()), "cạnh dài đúng 320px");
      assertEquals((double) (int) c[3] / (int) c[4], (double) th.getWidth() / th.getHeight(), 0.02, "giữ tỷ lệ");
      assertTrue(t.body().length < data.length);
      assertTrue(Files.exists(storage.resolve("thumbs").resolve(id + ".jpg")));
      assertDownloadEquals(tokB, id, data); // ảnh gốc nguyên vẹn qua 0x02
    }
    // ảnh nhỏ hơn 320px: không phóng to
    JsonNode small = uploadOk(a, conv, "IMAGE", "nho.png", "image/png", png(100, 40), null);
    BufferedImage st = ImageIO.read(new ByteArrayInputStream(download(token(a), small.get("attachmentId").asText(), 0, true).body()));
    assertEquals(100, st.getWidth());
    assertEquals(40, st.getHeight());

    // Decompression Bomb: PNG 10001x2 nhỏ về dung lượng nhưng vượt 10000 px → ERR_MEDIA_001 (đọc kích thước trước khi decode)
    byte[] bomb = png(10_001, 2);
    String bid = grant(a, conv, "IMAGE", "bomb.png", "image/png", bomb, null);
    assertEquals("ERR_MEDIA_001", upload(token(a), bid, bomb).get("code").asText());
    assertEquals(0, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id = ?", bid));
    assertFalse(Files.exists(media.partFile(bid)));
    assertFalse(Files.exists(storage.resolve("thumbs").resolve(bid + ".jpg")));

    // WebP (JDK không có reader): nhận, không thumbnail, 0x03 trả ERR_MEDIA_004
    byte[] webp = new byte[5_000];
    System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, webp, 0, 4);
    System.arraycopy("WEBP".getBytes(StandardCharsets.US_ASCII), 0, webp, 8, 4);
    JsonNode w = uploadOk(a, conv, "IMAGE", "a.webp", "image/webp", webp, null);
    assertFalse(w.get("hasThumbnail").asBoolean());
    assertEquals("ERR_MEDIA_004", download(token(a), w.get("attachmentId").asText(), 0, true).code());
  }

  // ====================================================================== 5. Video + Sound

  @Test
  void videoAndSoundRoundTrip() throws Exception {
    User an = newUser("An5"), binh = newUser("Binh5");
    TestClient a = login(an, ctl), b = login(binh, ctl);
    long conv = newP2p(a, binh.id());

    byte[] mp4 = new byte[250_000];
    new Random(6).nextBytes(mp4);
    byte[] box = {0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'm', 'p', '4', '2'};
    System.arraycopy(box, 0, mp4, 0, box.length);
    String vid = uploadOk(a, conv, "VIDEO", "demo.mp4", "video/mp4", mp4, 45_200).get("attachmentId").asText();
    expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "VIDEO", vid));
    JsonNode va = awaitMedia(b, PacketType.P2P_MSG_RECEIVE).get("attachment");
    assertEquals("video/mp4", va.get("mimeType").asText());
    assertEquals(45_200, va.get("durationMs").asInt());
    assertEquals("45200:video/mp4:" + mp4.length, str("SELECT CONCAT(duration_ms, ':', mime_type, ':', file_size_bytes) FROM message_attachments WHERE attachment_id = ?", vid));
    assertTrue(str("SELECT storage_path FROM message_attachments WHERE attachment_id = ?", vid).startsWith("videos/"));
    assertDownloadEquals(token(b), vid, mp4);

    // PCM 16 kHz, 16-bit, mono, 1 giây (đúng định dạng AudioRecorder)
    AudioFormat fmt = new AudioFormat(16000f, 16, 1, true, false);
    byte[] pcm = new byte[32_000];
    for (int i = 0; i < 16_000; i++) {
      short s = (short) (Math.sin(2 * Math.PI * 440 * i / 16000.0) * 12_000);
      pcm[2 * i] = (byte) s;
      pcm[2 * i + 1] = (byte) (s >> 8);
    }
    ByteArrayOutputStream wavOut = new ByteArrayOutputStream();
    AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(pcm), fmt, 16_000), AudioFileFormat.Type.WAVE, wavOut);
    byte[] wav = wavOut.toByteArray();
    String sid = uploadOk(a, conv, "SOUND", "voice.wav", "audio/wav", wav, 1_000).get("attachmentId").asText();
    expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "SOUND", sid));
    JsonNode sa = awaitMedia(b, PacketType.P2P_MSG_RECEIVE).get("attachment");
    assertEquals("audio/wav", sa.get("mimeType").asText());
    assertEquals(1_000, sa.get("durationMs").asInt());
    assertDownloadEquals(token(b), sid, wav);

    JsonNode hist = history(b, conv, null, 10);
    JsonNode msgs = hist.get("messages");
    assertEquals("SOUND", msgs.get(msgs.size() - 1).get("msgType").asText());
    assertEquals(1_000, msgs.get(msgs.size() - 1).get("attachment").get("durationMs").asInt());
    assertEquals("VIDEO", msgs.get(msgs.size() - 2).get("msgType").asText());
    // mp3 (ID3) cũng được nhận
    byte[] mp3 = new byte[20_000];
    System.arraycopy("ID3".getBytes(StandardCharsets.US_ASCII), 0, mp3, 0, 3);
    assertEquals("audio/mpeg", str("SELECT mime_type FROM message_attachments WHERE attachment_id = ?", uploadOk(a, conv, "SOUND", "song.mp3", "audio/mpeg", mp3, 4_000).get("attachmentId").asText()));
  }

  // ====================================================================== 6. Orphan cleanup

  @Test
  void orphanCleanupRemovesStaleUploads() throws Exception {
    User an = newUser("An6"), binh = newUser("Binh6");
    TestClient a = login(an, ctl);
    long conv = newP2p(a, binh.id());

    String oldImg = uploadOk(a, conv, "IMAGE", "cu.png", "image/png", png(500, 500), null).get("attachmentId").asText();
    String oldFile = uploadOk(a, conv, "FILE", "cu.pdf", "application/pdf", pdfLike(5_000, 7), null).get("attachmentId").asText();
    String fresh = uploadOk(a, conv, "FILE", "moi.pdf", "application/pdf", pdfLike(5_000, 8), null).get("attachmentId").asText();
    String sent = uploadOk(a, conv, "FILE", "da-gui.pdf", "application/pdf", pdfLike(5_000, 9), null).get("attachmentId").asText();
    expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "FILE", sent));

    long twoHoursAgo = TimeUtil.nowMs() - 2 * 3_600_000L;
    try (var c = pool.getConnection()) {
      update(c, "UPDATE message_attachments SET created_at = ? WHERE attachment_id IN (?, ?, ?)", twoHoursAgo, oldImg, oldFile, sent); // 'sent' đã gắn tin → phải được giữ
    }
    Path oldImgFile = storage.resolve(str("SELECT storage_path FROM message_attachments WHERE attachment_id = ?", oldImg));
    Path oldImgThumb = storage.resolve("thumbs").resolve(oldImg + ".jpg");
    Path sentFile = storage.resolve(str("SELECT storage_path FROM message_attachments WHERE attachment_id = ?", sent));
    Path freshFile = storage.resolve(str("SELECT storage_path FROM message_attachments WHERE attachment_id = ?", fresh));
    assertTrue(Files.exists(oldImgFile) && Files.exists(oldImgThumb));

    Path staleTmp = storage.resolve("tmp").resolve(uuid() + ".part");
    Path freshTmp = storage.resolve("tmp").resolve(uuid() + ".part");
    Files.write(staleTmp, new byte[10]);
    Files.write(freshTmp, new byte[10]);
    Files.setLastModifiedTime(staleTmp, FileTime.fromMillis(TimeUtil.nowMs() - 2 * 3_600_000L));

    int removed = media.cleanup(TimeUtil.nowMs());

    assertTrue(removed >= 2, "removed=" + removed);
    assertEquals(0, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id IN (?, ?)", oldImg, oldFile));
    assertFalse(Files.exists(oldImgFile));
    assertFalse(Files.exists(oldImgThumb));
    assertFalse(Files.exists(staleTmp));
    assertTrue(Files.exists(freshTmp), ".part còn mới phải được giữ");
    assertEquals(1, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id = ?", fresh));
    assertTrue(Files.exists(freshFile));
    assertEquals(1, count("SELECT COUNT(*) FROM message_attachments WHERE attachment_id = ?", sent), "tệp đã gắn tin không bao giờ bị dọn");
    assertTrue(Files.exists(sentFile));
  }

  // ====================================================================== 7. Lớp TlsBinaryClient (client thật) ↔ BinaryMediaServer

  @Test
  void clientLibraryUploadDownloadResumeCancelAndTokenRefresh() throws Exception {
    User an = newUser("An7"), binh = newUser("Binh7"), eve = newUser("Eve7");
    TestClient a = login(an, ctl), b = login(binh, ctl), e = login(eve, ctl);
    long conv = newP2p(a, binh.id());
    String tokA = token(a);
    java.util.concurrent.atomic.AtomicInteger refreshCalls = new java.util.concurrent.atomic.AtomicInteger();
    // lần đầu đưa token hỏng → server trả ERR_MEDIA_003 → client tự xin token mới (forceRefresh=true) rồi thử lại
    TlsBinaryClient cli = new TlsBinaryClient("localhost", bin.getPort(), TestTls.CLIENT_CRT, force -> {
      if (force) refreshCalls.incrementAndGet();
      return force ? tokA : "1.2.sai";
    });
    Path work = Files.createTempDirectory(storage, "clientwork");

    byte[] data = pdfLike(500_321, 11);
    Path src = work.resolve("src.bin");
    Files.write(src, data);
    String id = grant(a, conv, "FILE", "src.bin", "application/octet-stream", data, null);
    java.util.List<Long> seen = new java.util.ArrayList<>();
    TlsBinaryClient.UploadResult ur = cli.upload(id, src, (d, t) -> seen.add(d * 100 / t), new AtomicBoolean());
    assertEquals(id, ur.attachmentId());
    assertEquals(1, refreshCalls.get(), "token hỏng → đúng 1 lần làm mới");
    assertEquals(100L, seen.get(seen.size() - 1));
    expect(PacketType.MSG_ACK, sendMedia(a, conv, false, binh.id(), "FILE", id));

    TlsBinaryClient cliB = new TlsBinaryClient("localhost", bin.getPort(), TestTls.CLIENT_CRT, force -> token(b));
    Path dst = work.resolve("down.bin");
    cliB.download(id, false, dst, null, null);
    assertArrayEquals(data, Files.readAllBytes(dst));
    assertFalse(Files.exists(work.resolve("down.bin.download")));

    // hủy giữa chừng giữ lại .download → tải tiếp (Resume) khớp 100% SHA-256
    Path dst2 = work.resolve("down2.bin");
    AtomicBoolean cancel = new AtomicBoolean();
    ClientMediaException cancelled = assertThrows(ClientMediaException.class, () -> cliB.download(id, false, dst2, (d, t) -> {
      if (d > 100_000) cancel.set(true);
    }, cancel));
    assertEquals(ClientMediaException.CANCELLED, cancelled.code);
    long partial = Files.size(work.resolve("down2.bin.download"));
    assertTrue(partial > 100_000 && partial < data.length, "partial=" + partial);
    java.util.List<Long> resumed = new java.util.ArrayList<>();
    cliB.download(id, false, dst2, (d, t) -> resumed.add(d), null);
    assertTrue(resumed.get(0) > partial, "tiến độ phải tiếp nối từ offset đã tải");
    assertEquals(HashUtil.sha256Hex(data), HashUtil.sha256Hex(Files.readAllBytes(dst2)));

    // .download hỏng (sai nội dung) → sai SHA-256 → ERR_MEDIA_002 và xóa tệp hỏng
    Path dst3 = work.resolve("down3.bin");
    byte[] junk = new byte[150_000];
    Files.write(work.resolve("down3.bin.download"), junk);
    assertEquals("ERR_MEDIA_002", assertThrows(ClientMediaException.class, () -> cliB.download(id, false, dst3, null, null)).code);
    assertFalse(Files.exists(work.resolve("down3.bin.download")));
    assertFalse(Files.exists(dst3));

    // IDOR qua client thật
    TlsBinaryClient cliE = new TlsBinaryClient("localhost", bin.getPort(), TestTls.CLIENT_CRT, force -> token(e));
    assertEquals("ERR_CHAT_001", assertThrows(ClientMediaException.class, () -> cliE.download(id, false, work.resolve("steal.bin"), null, null)).code);

    // ảnh: upload + thumbnail 0x03
    byte[] img = png(900, 450);
    Path imgSrc = work.resolve("p.png");
    Files.write(imgSrc, img);
    String iid = grant(a, conv, "IMAGE", "p.png", "image/png", img, null);
    TlsBinaryClient cliA = new TlsBinaryClient("localhost", bin.getPort(), TestTls.CLIENT_CRT, force -> token(a));
    TlsBinaryClient.UploadResult iu = cliA.upload(iid, imgSrc, null, null);
    assertTrue(iu.hasThumbnail());
    assertEquals(900, iu.width());
    Path th = cliA.download(iid, true, work.resolve("t.jpg"), null, null);
    BufferedImage tb = ImageIO.read(th.toFile());
    assertEquals(320, tb.getWidth());
    assertEquals(160, tb.getHeight());

    // upload bị từ chối sớm: client phải báo đúng mã lỗi của server (không phải lỗi socket)
    String bad = grant(a, conv, "IMAGE", "bad.png", "image/png", exeBytes(), null);
    Path badSrc = work.resolve("bad.png");
    Files.write(badSrc, exeBytes());
    assertEquals("ERR_MEDIA_001", assertThrows(ClientMediaException.class, () -> cliA.upload(bad, badSrc, null, null)).code);
  }

  static byte[] exeBytes() {
    byte[] x = new byte[30_000];
    new Random(9).nextBytes(x);
    x[0] = 'M';
    x[1] = 'Z';
    return x;
  }

  // ------------------------------------------------ P2P mới chưa có tin nhắn: gửi media ngay bằng receiverId

  @Test
  void media_onFreshP2p_withoutPriorTextMessage() throws Exception {
    User ua = newUser("An"), ub = newUser("Binh");
    TestClient a = login(ua, ctl), b = login(ub, ctl);
    String key = Math.min(a.userId, b.userId) + ":" + Math.max(a.userId, b.userId);
    assertEquals(0, count("SELECT COUNT(*) FROM conversations WHERE p2p_pair_key = ?", key));

    byte[] data = pdfLike(5000, 11);
    Map<String, Object> req = new HashMap<>();
    req.put("conversationId", null);
    req.put("receiverId", b.userId);
    req.put("msgType", "FILE");
    req.put("originalName", "bao-cao.pdf");
    req.put("mimeType", "application/pdf");
    req.put("fileSizeBytes", data.length);
    req.put("sha256", HashUtil.sha256Hex(data));
    Packet g = expect(PacketType.MEDIA_UPLOAD_GRANTED, a.call(PacketType.MEDIA_INIT_UPLOAD, req));
    long conv = g.payload().get("conversationId").asLong();
    String attId = g.payload().get("attachmentId").asText();
    assertEquals(String.valueOf(conv), str("SELECT conversation_id FROM conversations WHERE p2p_pair_key = ?", key));
    assertEquals(0, count("SELECT COUNT(*) FROM messages WHERE conversation_id = ?", conv));

    // xin lại lần nữa vẫn ra cùng hội thoại (p2p_pair_key duy nhất)
    Packet g2 = expect(PacketType.MEDIA_UPLOAD_GRANTED, a.call(PacketType.MEDIA_INIT_UPLOAD, req));
    assertEquals(conv, g2.payload().get("conversationId").asLong());

    JsonNode up = upload(token(a), attId, data);
    assertEquals("UPLOAD_COMPLETE", up.path("status").asText(), up::toString);
    Packet ack = expect(PacketType.MSG_ACK, sendMedia(a, conv, false, b.userId, "FILE", attId));
    assertEquals(conv, ack.payload().get("conversationId").asLong(), "tin gửi theo receiverId rơi vào đúng hội thoại đã tạo");
    JsonNode got = awaitMedia(b, PacketType.P2P_MSG_RECEIVE);
    assertEquals("bao-cao.pdf", got.get("attachment").get("originalName").asText());
    assertDownloadEquals(token(b), attId, data);

    // tham số sai
    req.put("receiverId", a.userId);
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.MEDIA_INIT_UPLOAD, req));
    req.put("receiverId", 999_999_999L);
    expectError(ErrorCode.ERR_CHAT_003, a.call(PacketType.MEDIA_INIT_UPLOAD, req));
    req.put("receiverId", null);
    expectError(ErrorCode.ERR_CHAT_002, a.call(PacketType.MEDIA_INIT_UPLOAD, req));
  }
}
