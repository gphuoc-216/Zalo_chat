package com.zalochat.client.network;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.media.ClientMediaException;
import com.zalochat.shared.protocol.BinaryHeader;
import com.zalochat.shared.protocol.BinaryHeader.OpCode;
import com.zalochat.shared.util.HashUtil;
import com.zalochat.shared.util.JsonUtil;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * Port 5001 (TLS 1.2/1.3, chỉ tin server.crt): upload/download theo chunk 64 KB, báo tiến độ, hủy giữa chừng,
 * kiểm tra SHA-256 sau khi tải và Resume (tệp dở dang {@code <đích>.download} + gửi lại offset).
 * Mỗi thao tác dùng 1 kết nối riêng nên không bao giờ làm nghẽn kênh chat Port 5000. KHÔNG log transferToken.
 */
public final class TlsBinaryClient {

  /** Lấy transferToken; forceRefresh=true khi server báo ERR_MEDIA_003 (token sắp hết hạn → gọi TOKEN_REFRESH_REQUEST). */
  public interface TokenSource {
    String get(boolean forceRefresh) throws Exception;
  }

  public interface Progress {
    void onProgress(long done, long total);
  }

  public record UploadResult(String attachmentId, Integer width, Integer height, boolean hasThumbnail) {}

  private static final int CHUNK = BinaryHeader.CHUNK_SIZE;

  private final String host;
  private final int port;
  private final Path trustedCert;
  private final TokenSource tokens;

  public TlsBinaryClient(String host, int port, Path trustedCert, TokenSource tokens) {
    this.host = host;
    this.port = port;
    this.trustedCert = trustedCert;
    this.tokens = tokens;
  }

  // ------------------------------------------------------------------ upload

  /** Blocking — gọi từ luồng nền. Slot (attachmentId) đã được cấp bằng MEDIA_INIT_UPLOAD trên Port 5000. */
  public UploadResult upload(String attachmentId, Path file, Progress progress, AtomicBoolean cancel) throws IOException {
    for (int attempt = 0; ; attempt++) {
      try {
        return doUpload(token(attempt > 0), attachmentId, file, progress, cancel);
      } catch (ClientMediaException e) {
        if (attempt == 0 && "ERR_MEDIA_003".equals(e.code)) continue; // token hết hạn: xin token mới rồi thử lại 1 lần
        throw e;
      }
    }
  }

  private UploadResult doUpload(String token, String attachmentId, Path file, Progress progress, AtomicBoolean cancel) throws IOException {
    long size = Files.size(file);
    try (SSLSocket s = connect()) {
      OutputStream out = s.getOutputStream();
      InputStream in = new BufferedInputStream(s.getInputStream());
      Map<String, Object> h = new LinkedHashMap<>();
      h.put("transferToken", token);
      h.put("attachmentId", attachmentId);
      h.put("fileSize", size);
      try {
        new BinaryHeader(OpCode.UPLOAD, JsonUtil.toTree(h)).writeTo(out);
        byte[] buf = new byte[CHUNK];
        long done = 0;
        int lastPct = -1;
        try (InputStream src = Files.newInputStream(file)) {
          for (int n; (n = src.readNBytes(buf, 0, CHUNK)) > 0; ) {
            if (cancel != null && cancel.get()) throw new ClientMediaException(ClientMediaException.CANCELLED, "Đã hủy");
            out.write(buf, 0, n);
            done += n;
            int pct = (int) (done * 100 / size);
            if (progress != null && pct != lastPct) {
              lastPct = pct;
              progress.onProgress(done, size);
            }
          }
        }
        out.flush();
      } catch (ClientMediaException e) {
        throw e;
      } catch (IOException writeFail) { // server có thể đã từ chối sớm (token/slot sai) rồi đóng: thử đọc lý do thật
        JsonNode early = null;
        try {
          early = readLine(in);
        } catch (IOException ignored) {
          // không đọc được phản hồi → giữ lỗi ghi gốc
        }
        if (early != null && "ERROR".equals(early.path("status").asText())) throw error(early);
        throw writeFail;
      }
      JsonNode r = readLine(in);
      if (!"UPLOAD_COMPLETE".equals(r.path("status").asText())) throw error(r);
      return new UploadResult(
          r.path("attachmentId").asText(attachmentId),
          r.hasNonNull("width") ? r.get("width").asInt() : null,
          r.hasNonNull("height") ? r.get("height").asInt() : null,
          r.path("hasThumbnail").asBoolean());
    }
  }

  // ---------------------------------------------------------------- download

  /**
   * Tải {@code attachmentId} (thumb=true: bản thumbnail 0x03) về {@code target}. Nếu có sẵn {@code target.download} từ lần tải dở
   * thì tiếp tục từ offset đó. Xong → kiểm tra SHA-256 → đổi tên thành target. Hủy/đứt mạng giữ lại .download để Resume.
   */
  public Path download(String attachmentId, boolean thumb, Path target, Progress progress, AtomicBoolean cancel) throws IOException {
    Files.createDirectories(target.toAbsolutePath().getParent());
    Path part = target.resolveSibling(target.getFileName() + ".download");
    boolean refreshed = false;
    boolean restarted = false;
    while (true) {
      long offset = Files.exists(part) ? Files.size(part) : 0;
      try {
        String sha = doDownload(token(refreshed), attachmentId, thumb, part, offset, progress, cancel);
        return finish(part, target, sha);
      } catch (ClientMediaException e) {
        if ("ERR_MEDIA_003".equals(e.code) && !refreshed) {
          refreshed = true;
          continue;
        }
        if ("ERR_CHAT_002".equals(e.code) && offset > 0 && !restarted) { // offset không còn hợp lệ (tệp đổi): tải lại từ đầu
          restarted = true;
          Files.deleteIfExists(part);
          continue;
        }
        throw e;
      }
    }
  }

  /** @return SHA-256 của tệp đầy đủ do máy chủ báo. */
  private String doDownload(String token, String attachmentId, boolean thumb, Path part, long offset, Progress progress, AtomicBoolean cancel) throws IOException {
    try (SSLSocket s = connect()) {
      Map<String, Object> h = new LinkedHashMap<>();
      h.put("transferToken", token);
      h.put("attachmentId", attachmentId);
      h.put("offset", offset);
      new BinaryHeader(thumb ? OpCode.DOWNLOAD_THUMB : OpCode.DOWNLOAD, JsonUtil.toTree(h)).writeTo(s.getOutputStream());
      InputStream in = new BufferedInputStream(s.getInputStream(), CHUNK);
      JsonNode meta = readLine(in);
      if (!"OK".equals(meta.path("status").asText())) throw error(meta);
      long remaining = meta.get("remainingBytes").asLong();
      long total = offset + remaining;
      byte[] buf = new byte[CHUNK];
      long done = offset;
      int lastPct = -1;
      StandardOpenOption mode = offset > 0 ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING;
      try (OutputStream fo = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE, mode)) {
        while (remaining > 0) {
          if (cancel != null && cancel.get()) throw new ClientMediaException(ClientMediaException.CANCELLED, "Đã hủy");
          int n = in.readNBytes(buf, 0, (int) Math.min(CHUNK, remaining));
          if (n <= 0) throw new EOFException("Máy chủ ngắt kết nối giữa chừng");
          fo.write(buf, 0, n);
          remaining -= n;
          done += n;
          int pct = total == 0 ? 100 : (int) (done * 100 / total);
          if (progress != null && pct != lastPct) {
            lastPct = pct;
            progress.onProgress(done, total);
          }
        }
      }
      return meta.path("sha256").asText();
    }
  }

  private Path finish(Path part, Path target, String expectedSha) throws IOException {
    String computed;
    try (InputStream in = Files.newInputStream(part)) {
      computed = HashUtil.sha256Hex(in);
    }
    if (!computed.equalsIgnoreCase(expectedSha)) {
      Files.deleteIfExists(part); // tệp hỏng: xóa để lần sau tải lại từ đầu
      throw new ClientMediaException("ERR_MEDIA_002", "Tệp tải về bị sai mã SHA-256, vui lòng thử lại");
    }
    try {
      Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (java.nio.file.AtomicMoveNotSupportedException e) {
      Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
    }
    return target;
  }

  // ------------------------------------------------- chia sẻ màn hình (0x04 / 0x05)

  /** Kênh đẩy khung hình của người trình chiếu: mỗi khung = [int32 độ dài | JPEG]. */
  public static final class ScreenPush implements AutoCloseable {
    private final SSLSocket socket;
    private final DataOutputStream out;

    private ScreenPush(SSLSocket socket) throws IOException {
      this.socket = socket;
      this.out = new DataOutputStream(new java.io.BufferedOutputStream(socket.getOutputStream(), CHUNK));
    }

    public synchronized void send(byte[] jpeg) throws IOException {
      out.writeInt(jpeg.length);
      out.write(jpeg);
      out.flush();
    }

    /** Gửi khung độ dài 0 (báo dừng) rồi đóng; idempotent. */
    @Override
    public synchronized void close() {
      try {
        if (!socket.isClosed()) {
          out.writeInt(0);
          out.flush();
        }
      } catch (IOException ignored) {
        // server đã đóng trước: không còn gì để báo
      }
      try {
        socket.close();
      } catch (IOException ignored) {
        // đã đóng
      }
    }
  }

  /** Kênh nhận khung hình của người xem. */
  public static final class ScreenSubscription implements AutoCloseable {
    private final SSLSocket socket;
    private final DataInputStream in;

    private ScreenSubscription(SSLSocket socket, InputStream in) {
      this.socket = socket;
      this.in = new DataInputStream(in);
    }

    /** Blocking. @return JPEG kế tiếp; null khi phiên chia sẻ kết thúc (khung độ dài 0, server đóng hoặc {@link #close()} từ luồng khác). */
    public byte[] readFrame() throws IOException {
      try {
        int len = in.readInt();
        if (len == 0) return null;
        if (len < 0 || len > 4_000_000) throw new IOException("Khung hình không hợp lệ");
        byte[] frame = new byte[len];
        in.readFully(frame);
        return frame;
      } catch (EOFException | java.net.SocketException e) {
        return null;
      }
    }

    @Override
    public void close() {
      try {
        socket.close();
      } catch (IOException ignored) {
        // đã đóng
      }
    }
  }

  /** Người trình chiếu (đã SCREEN_SHARE_START trên Port 5000) mở kênh đẩy. @throws ClientMediaException khi server từ chối (vd. ERR_CHAT_001). */
  public ScreenPush openScreenPush(long conversationId) throws IOException {
    return new ScreenPush(openScreen(OpCode.SCREEN_FRAME_PUSH, conversationId, null, 30_000).socket());
  }

  /** Thành viên hội thoại mở kênh xem. @throws ClientMediaException ERR_CHAT_001 (không phải thành viên) / ERR_CHAT_003 (không ai đang chia sẻ). */
  public ScreenSubscription openScreenSubscribe(long conversationId) throws IOException {
    return openScreenSubscribe(conversationId, null);
  }

  /** Xem màn hình của đúng {@code sharerId} (hội thoại có nhiều người cùng chia sẻ); null = người phát bất kỳ. */
  public ScreenSubscription openScreenSubscribe(long conversationId, Long sharerId) throws IOException {
    OpenedScreen o = openScreen(OpCode.SCREEN_FRAME_SUBSCRIBE, conversationId, sharerId, 0);
    return new ScreenSubscription(o.socket(), o.in());
  }

  private record OpenedScreen(SSLSocket socket, InputStream in) {}

  private OpenedScreen openScreen(OpCode op, long conversationId, Long sharerId, int soTimeoutMs) throws IOException {
    for (int attempt = 0; ; attempt++) {
      SSLSocket s = connect();
      try {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("transferToken", token(attempt > 0));
        h.put("conversationId", conversationId);
        if (sharerId != null) h.put("sharerId", sharerId);
        new BinaryHeader(op, JsonUtil.toTree(h)).writeTo(s.getOutputStream());
        InputStream in = new BufferedInputStream(s.getInputStream(), CHUNK);
        JsonNode r = readLine(in);
        if (!"OK".equals(r.path("status").asText())) throw error(r);
        s.setSoTimeout(soTimeoutMs);
        return new OpenedScreen(s, in);
      } catch (ClientMediaException e) {
        s.close();
        if (attempt == 0 && "ERR_MEDIA_003".equals(e.code)) continue; // token hết hạn: làm mới rồi thử lại 1 lần
        throw e;
      } catch (IOException | RuntimeException e) {
        s.close();
        throw e;
      }
    }
  }

  // ----------------------------------------------------------------- helpers

  private String token(boolean forceRefresh) throws IOException {
    try {
      return tokens.get(forceRefresh);
    } catch (IOException e) {
      throw e;
    } catch (Exception e) {
      throw new IOException("Không lấy được transferToken: " + e.getMessage(), e);
    }
  }

  private SSLSocket connect() throws IOException {
    SSLContext ctx = TlsControlClient.trustOnly(trustedCert);
    Socket plain = new Socket();
    try {
      plain.connect(new InetSocketAddress(host, port), 10_000);
      SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true);
      SSLParameters p = s.getSSLParameters();
      p.setEndpointIdentificationAlgorithm("HTTPS"); // CN/SAN phải khớp host — KHÔNG TrustAll
      p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
      s.setSSLParameters(p);
      s.setSoTimeout(30_000);
      s.startHandshake();
      return s;
    } catch (IOException | RuntimeException e) {
      try {
        plain.close();
      } catch (IOException ignored) {
        // đã lỗi sẵn
      }
      throw e;
    }
  }

  private static JsonNode readLine(InputStream in) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) != -1 && b != '\n') {
      if (line.size() > 16_384) throw new IOException("Phản hồi không hợp lệ");
      line.write(b);
    }
    if (b == -1 && line.size() == 0) throw new EOFException("Máy chủ đóng kết nối");
    return JsonUtil.MAPPER.readTree(line.toString(StandardCharsets.UTF_8));
  }

  private static ClientMediaException error(JsonNode n) {
    return new ClientMediaException(n.path("code").asText("ERR_SYS_500"), n.path("message").asText("Lỗi máy chủ"));
  }
}
