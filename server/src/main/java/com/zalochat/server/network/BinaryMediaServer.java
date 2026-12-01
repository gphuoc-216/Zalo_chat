package com.zalochat.server.network;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zalochat.server.config.SslContextFactory;
import com.zalochat.server.service.AuthService.AuthException;
import com.zalochat.server.service.MediaService;
import com.zalochat.server.service.ScreenShareService;
import com.zalochat.shared.protocol.BinaryHeader;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.util.JsonUtil;
import com.zalochat.shared.util.MagicBytesUtil;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port 5001: TLS 1.2/1.3 + khung nhị phân ZLCH (docs/API-CONTRACTS §2.1). Mỗi kết nối phục vụ đúng 1 thao tác
 * (UPLOAD / DOWNLOAD / DOWNLOAD_THUMB) rồi đóng; riêng SCREEN_FRAME_PUSH / SUBSCRIBE giữ kết nối dài và chạy ở executor riêng. Luôn stream bằng buffer cố định 64 KB — không đọc cả tệp vào RAM.
 */
public final class BinaryMediaServer implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(BinaryMediaServer.class);
  private static final int CHUNK = BinaryHeader.CHUNK_SIZE;
  private static final int IO_TIMEOUT_MS = 30_000;
  private static final long DRAIN_LIMIT = 8L << 20;

  private final SSLContext sslContext;
  private final int requestedPort;
  private final MediaService media;
  private final ExecutorService mediaExecutor =
      Executors.newFixedThreadPool(
          16,
          r -> {
            Thread t = new Thread(r, "media-io");
            t.setDaemon(true);
            return t;
          });
  /** Kết nối chia sẻ màn hình sống lâu: tách khỏi mediaExecutor để không chiếm hết luồng upload/download. */
  // [ÔN TẬP] Pool riêng cho kết nối chia sẻ sống lâu, không chiếm luồng upload/download
  private final ExecutorService screenExecutor =
      Executors.newCachedThreadPool(
          r -> {
            Thread t = new Thread(r, "screen-io");
            t.setDaemon(true);
            return t;
          });
  // [ÔN TẬP] Khung > 1.5 MB là bất thường -> từ chối
  static final int MAX_SCREEN_FRAME = 1_500_000; // JPEG 1280px q0.6 chỉ ~35-70 KB; chặn khung bất thường
  private final Semaphore bigVideoSlots = new Semaphore(8); // Video > 20 MB truyền đồng thời tối đa 8
  private volatile SSLServerSocket serverSocket;

  public BinaryMediaServer(SSLContext sslContext, int port, MediaService media) {
    this.sslContext = sslContext;
    this.requestedPort = port;
    this.media = media;
  }

  public void start() throws IOException {
    serverSocket = SslContextFactory.newServerSocket(sslContext, requestedPort);
    Thread t = new Thread(this::acceptLoop, "media-accept");
    t.setDaemon(true);
    t.start();
    log.info("BinaryMediaServer listening on port {} (TLS 1.2/1.3)", serverSocket.getLocalPort());
  }

  public int getPort() {
    return serverSocket.getLocalPort();
  }

  private void acceptLoop() {
    SSLServerSocket ss = serverSocket;
    while (!ss.isClosed()) {
      try {
        SSLSocket s = (SSLSocket) ss.accept();
        mediaExecutor.execute(() -> handle(s));
      } catch (IOException e) {
        if (!ss.isClosed()) log.warn("media accept failed: {}", e.getMessage());
      } catch (java.util.concurrent.RejectedExecutionException e) {
        return; // đang tắt
      }
    }
  }

  private void handle(SSLSocket sock) {
    boolean handedOver = false;
    try {
      sock.setSoTimeout(IO_TIMEOUT_MS);
      sock.startHandshake();
      InputStream in = new BufferedInputStream(sock.getInputStream(), CHUNK);
      OutputStream out = sock.getOutputStream();
      BinaryHeader h = BinaryHeader.readFrom(in);
      try {
        switch (h.opCode()) {
          case UPLOAD -> upload(sock, in, out, h.json());
          case DOWNLOAD -> download(out, h.json(), false);
          case DOWNLOAD_THUMB -> download(out, h.json(), true);
          case SCREEN_FRAME_PUSH, SCREEN_FRAME_SUBSCRIBE -> {
            ScreenShareService screen = media.screenShare();
            long uid = media.verifyToken(h.json().path("transferToken").asText(null));
            long conv = h.json().path("conversationId").asLong(0);
            if (h.opCode() == BinaryHeader.OpCode.SCREEN_FRAME_PUSH) {
              ScreenShareService.Share share = screen.attachPusher(uid, conv);
              handedOver = true;
              screenExecutor.execute(() -> pushLoop(sock, in, out, screen, share));
            } else {
              JsonNode sharer = h.json().path("sharerId");
              ScreenShareService.Share share = screen.subscribeTarget(uid, conv, sharer.canConvertToLong() ? sharer.asLong() : null);
              ScreenShareService.Subscriber sub = screen.subscribe(share);
              handedOver = true;
              screenExecutor.execute(() -> subscribeLoop(sock, out, screen, share, sub));
            }
          }
        }
      } catch (AuthException e) {
        replyError(out, e.code, e.getMessage());
        drain(sock, in); // client có thể đang đẩy dữ liệu: đọc bỏ (có giới hạn) để nó nhận được phản hồi thay vì bị RST
      } catch (RuntimeException e) {
        log.error("media handler error", e);
        replyError(out, ErrorCode.ERR_SYS_500, null);
      }
    } catch (IOException e) {
      log.debug("media connection ended: {}", e.toString());
    } finally {
      if (!handedOver) closeQuietly(sock);
    }
  }

  // ------------------------------------------- 0x04 SCREEN_FRAME_PUSH / 0x05 SCREEN_FRAME_SUBSCRIBE

  /** Người phát: nhận chuỗi [int32 độ dài | JPEG] (độ dài 0 = dừng) và relay cho người xem. Đứt kết nối = dừng phiên. */
  private void pushLoop(SSLSocket sock, InputStream in, OutputStream out, ScreenShareService screen, ScreenShareService.Share share) {
    try {
      // [ÔN TẬP] Nhớ socket để đóng được khi phiên dừng
      share.setPusherConnection(sock);
      writeLine(out, JsonUtil.MAPPER.createObjectNode().put("status", "OK"));
      DataInputStream d = new DataInputStream(in);
      while (true) {
        int len = d.readInt();
        // [ÔN TẬP] len = 0 nghĩa là người phát dừng
        if (len == 0) break; // người phát chủ động dừng
        // [ÔN TẬP] Kích thước bậy -> ngắt
        if (len < 0 || len > MAX_SCREEN_FRAME) {
          log.info("Khung hình màn hình sai kích thước ({}), ngắt kênh đẩy", len);
          break;
        }
        byte[] frame = new byte[len];
        d.readFully(frame);
        // [ÔN TẬP] Phải bắt đầu bằng FF D8 FF (JPEG) -> chống gửi dữ liệu rác
        if (len < 3 || (frame[0] & 0xFF) != 0xFF || (frame[1] & 0xFF) != 0xD8 || (frame[2] & 0xFF) != 0xFF) { // không phải JPEG
          log.info("Khung hình không phải JPEG, ngắt kênh đẩy");
          break;
        }
        // [ÔN TẬP] Chuyển khung cho người xem
        screen.relay(share, frame);
      }
    } catch (IOException e) {
      log.debug("screen push ended: {}", e.toString());
    } finally {
      // [ÔN TẬP] Kênh đẩy đứt/đóng -> dừng phiên, báo mọi người
      screen.pusherEnded(share);
      closeQuietly(sock);
    }
  }

  /** Người xem: trả {"status":"OK"} rồi ghi từng khung mới nhất; phiên kết thúc → ghi độ dài 0 và đóng. */
  private void subscribeLoop(SSLSocket sock, OutputStream out, ScreenShareService screen, ScreenShareService.Share share, ScreenShareService.Subscriber sub) {
    try {
      sock.setSoTimeout(0);
      writeLine(out, JsonUtil.MAPPER.createObjectNode().put("status", "OK"));
      DataOutputStream d = new DataOutputStream(out);
      while (!sock.isClosed()) {
        // [ÔN TẬP] Lấy khung mới nhất, chờ tối đa 1 s (để còn kiểm socket đã đóng chưa)
        byte[] f = sub.next(1_000);
        if (f == null) continue;
        // [ÔN TẬP] Phiên hết -> ghi 0 báo client rồi thoát
        if (f == ScreenShareService.Subscriber.END) {
          d.writeInt(0);
          d.flush();
          break;
        }
        // [ÔN TẬP] Gửi [độ dài | JPEG] cho người xem
        d.writeInt(f.length);
        d.write(f);
        d.flush();
      }
    } catch (IOException e) {
      log.debug("screen viewer ended: {}", e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      // [ÔN TẬP] Dọn người xem khi thoát
      screen.unsubscribe(share, sub);
      closeQuietly(sock);
    }
  }

  private static void closeQuietly(SSLSocket sock) {
    try {
      sock.close();
    } catch (IOException e) {
      log.debug("close media socket: {}", e.toString());
    }
  }

  // ---------------------------------------------------------------- 0x01 UPLOAD

  private void upload(SSLSocket sock, InputStream in, OutputStream out, JsonNode h) throws IOException {
    long uid = media.verifyToken(h.path("transferToken").asText(null));
    MediaService.Slot slot = media.claimSlot(h.path("attachmentId").asText(null), uid);
    Path part = media.partFile(slot.attachmentId());
    boolean big = "VIDEO".equals(slot.msgType()) && slot.size() > MediaService.BIG_VIDEO_BYTES;
    boolean held = false;
    try {
      if (big) {
        try {
          held = bigVideoSlots.tryAcquire(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        if (!held) throw new AuthException(ErrorCode.ERR_SYS_500, "Máy chủ đang bận truyền video, hãy thử lại sau");
      }
      byte[] head = new byte[MagicBytesUtil.HEAD_BYTES];
      int headLen = 0;
      MessageDigest md = sha256();
      byte[] buf = new byte[CHUNK];
      long remaining = slot.size();
      try (OutputStream fo = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
        while (remaining > 0) {
          int want = (int) Math.min(CHUNK, remaining);
          int n = in.readNBytes(buf, 0, want);
          if (n < want) throw new EOFException("Client ngắt kết nối giữa chừng");
          if (headLen == 0) {
            headLen = Math.min(head.length, n);
            System.arraycopy(buf, 0, head, 0, headLen);
          }
          md.update(buf, 0, n);
          fo.write(buf, 0, n);
          remaining -= n;
        }
      } catch (IOException e) { // đứt mạng/timeout: xóa ngay .part
        Files.deleteIfExists(part);
        log.info("Upload {} bị gián đoạn: {}", slot.attachmentId(), e.getClass().getSimpleName());
        return;
      }
      MediaService.UploadResult r = media.finishUpload(slot, part, head, headLen, HexFormat.of().formatHex(md.digest()));
      ObjectNode ok = JsonUtil.MAPPER.createObjectNode().put("status", "UPLOAD_COMPLETE").put("attachmentId", slot.attachmentId());
      if (r.width() != null) ok.put("width", r.width());
      if (r.height() != null) ok.put("height", r.height());
      ok.put("hasThumbnail", r.hasThumbnail());
      writeLine(out, ok);
    } catch (AuthException e) {
      Files.deleteIfExists(part); // lỗi trước khi nhận xong (vd. hết slot Semaphore)
      throw e;
    } finally {
      if (held) bigVideoSlots.release();
    }
  }

  // ------------------------------------------------------- 0x02 DOWNLOAD / 0x03 THUMB

  private void download(OutputStream out, JsonNode h, boolean thumb) throws IOException {
    long uid = media.verifyToken(h.path("transferToken").asText(null));
    MediaService.Download d = media.openDownload(uid, h.path("attachmentId").asText(null), thumb);
    long offset = h.path("offset").asLong(0);
    if (offset < 0 || offset > d.size()) throw new AuthException(ErrorCode.ERR_CHAT_002, "offset không hợp lệ");
    boolean held = false;
    try {
      if (d.bigVideo()) {
        try {
          held = bigVideoSlots.tryAcquire(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        if (!held) throw new AuthException(ErrorCode.ERR_SYS_500, "Máy chủ đang bận truyền video, hãy thử lại sau");
      }
      long remaining = d.size() - offset;
      writeLine(out, JsonUtil.MAPPER.createObjectNode().put("status", "OK").put("remainingBytes", remaining).put("sha256", d.sha256()));
      byte[] buf = new byte[CHUNK];
      try (RandomAccessFile raf = new RandomAccessFile(d.file().toFile(), "r")) {
        raf.seek(offset); // Resume
        while (remaining > 0) {
          int n = raf.read(buf, 0, (int) Math.min(CHUNK, remaining));
          if (n < 0) throw new EOFException("Tệp bị cắt ngắn trên máy chủ");
          out.write(buf, 0, n);
          remaining -= n;
        }
      }
      out.flush();
    } finally {
      if (held) bigVideoSlots.release();
    }
  }

  // --------------------------------------------------------------------- helpers

  private static void replyError(OutputStream out, ErrorCode code, String message) {
    try {
      ObjectNode n = JsonUtil.MAPPER.createObjectNode().put("status", "ERROR").put("code", code.name());
      n.put("message", message != null ? message : code.defaultMessage());
      writeLine(out, n);
    } catch (IOException e) {
      log.debug("Không gửi được lỗi cho client: {}", e.toString());
    }
  }

  private static void writeLine(OutputStream out, JsonNode n) throws IOException {
    out.write((JsonUtil.toJson(n) + "\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  private static void drain(SSLSocket sock, InputStream in) {
    try {
      sock.setSoTimeout(2_000);
      byte[] buf = new byte[CHUNK];
      long total = 0;
      for (int n; total < DRAIN_LIMIT && (n = in.read(buf)) != -1; ) total += n;
    } catch (IOException e) {
      log.debug("drain: {}", e.toString());
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    SSLServerSocket ss = serverSocket;
    if (ss != null) {
      try {
        ss.close();
      } catch (IOException e) {
        log.debug("close media socket: {}", e.getMessage());
      }
    }
    mediaExecutor.shutdownNow();
    screenExecutor.shutdownNow();
  }
}
