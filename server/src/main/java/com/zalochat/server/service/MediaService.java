package com.zalochat.server.service;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.dao.AttachmentDAO;
import com.zalochat.server.dao.ConversationDAO;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.server.service.AuthService.AuthException;
import com.zalochat.shared.model.Attachment;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.MagicBytesUtil;
import com.zalochat.shared.util.TimeUtil;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * F04/F07/F08/F09: cấp slot upload (Port 5000), xác thực transferToken, kiểm tra Magic Bytes/Image Bomb, sinh thumbnail,
 * lưu tệp theo UUID (không bao giờ dùng originalName làm đường dẫn) và dọn rác định kỳ. KHÔNG log transferToken.
 */
public final class MediaService implements AutoCloseable {

  public record InitReq(
      Long conversationId, Long receiverId, String msgType, String originalName, String mimeType, Long fileSizeBytes, String sha256,
      Integer durationMs, Integer width, Integer height) {}

  /** conversationId: hội thoại đã dùng (P2P mới được server tạo khi client chỉ gửi receiverId). */
  public record Granted(String attachmentId, long expiresAtMs, long conversationId) {}

  /** Slot PENDING (trong RAM, TTL 10 phút): schema DB không có cột trạng thái; bản ghi chỉ được tạo khi tệp đã tải xong và qua kiểm tra. */
  public record Slot(
      String attachmentId, long userId, String msgType, String originalName, String mime, long size, String sha256,
      Integer durationMs, Integer width, Integer height, long expiresAtMs) {}

  public record UploadResult(Integer width, Integer height, boolean hasThumbnail) {}

  /** Tệp đã qua kiểm tra quyền, sẵn sàng stream. bigVideo = Video > 20 MB (bị giới hạn bởi Semaphore(8)). */
  public record Download(Path file, long size, String sha256, boolean bigVideo) {}

  private static final Logger log = LoggerFactory.getLogger(MediaService.class);
  public static final long BIG_VIDEO_BYTES = 20L * 1024 * 1024;
  static final long SLOT_TTL_MS = 600_000;
  static final long STALE_MS = 3_600_000; // .part / bản ghi mồ côi quá 1 giờ
  static final long CLEANUP_PERIOD_MIN = 30;
  static final int MAX_PIXELS_SIDE = 10_000;
  static final int THUMB_MAX = 320;
  private static final int MAX_PENDING_PER_USER = 20;
  private static final long MIN_FREE_RESERVE = 64L * 1024 * 1024;
  private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");
  private static final Map<String, Long> MAX_SIZE =
      Map.of("FILE", 50L << 20, "IMAGE", 15L << 20, "VIDEO", 100L << 20, "SOUND", 20L << 20);

  private final DbPool pool;
  private final byte[] tokenSecret;
  private final Path root;
  private final AttachmentDAO dao = new AttachmentDAO();
  private final ConversationDAO convDao = new ConversationDAO();
  private final UserDAO userDao;
  private final ConcurrentHashMap<String, Slot> pending = new ConcurrentHashMap<>();
  private final ScheduledExecutorService janitor =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "media-cleanup");
            t.setDaemon(true);
            return t;
          });

  public MediaService(DbPool pool, byte[] tokenSecret, Path storageDir) throws IOException {
    this.pool = pool;
    this.userDao = new UserDAO(pool);
    this.tokenSecret = tokenSecret;
    this.root = storageDir.toAbsolutePath().normalize();
    Files.createDirectories(root.resolve("tmp"));
    Files.createDirectories(root.resolve("thumbs"));
    janitor.scheduleWithFixedDelay(
        () -> {
          try {
            cleanup(TimeUtil.nowMs());
          } catch (RuntimeException e) {
            log.warn("Dọn media lỗi: {}", e.toString());
          }
        },
        CLEANUP_PERIOD_MIN, CLEANUP_PERIOD_MIN, TimeUnit.MINUTES);
  }

  public Path storageRoot() {
    return root;
  }

  // ------------------------------------------------------ MEDIA_INIT_UPLOAD (Port 5000)

  public Packet initUpload(ClientSession s, Packet p) {
    InitReq r = ChatService.body(p, InitReq.class);
    long me = s.getUserId();
    if ((r.conversationId() == null && r.receiverId() == null) || r.msgType() == null || !MAX_SIZE.containsKey(r.msgType()) || r.fileSizeBytes() == null) {
      throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId (hoặc receiverId), msgType hoặc fileSizeBytes");
    }
    long convId;
    try {
      if (r.conversationId() != null) {
        convId = r.conversationId();
        if (pool.read(c -> convDao.roleOf(c, convId, me)).isEmpty()) throw ChatService.err(ErrorCode.ERR_CHAT_001, null);
      } else { // P2P mới chưa có tin nào: tìm hoặc tạo hội thoại theo p2p_pair_key (cùng đường với P2P_MSG_SEND)
        long peer = r.receiverId();
        if (peer == me) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Người nhận không hợp lệ");
        if (pool.read(c -> userDao.findProfile(c, peer)).isEmpty()) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Người nhận không tồn tại");
        convId = pool.read(c -> convDao.findOrCreateP2p(c, me, peer, TimeUtil.nowMs()));
      }
    } catch (SQLException e) {
      throw ChatService.sys(e);
    }
    String name = cleanName(r.originalName());
    if (MagicBytesUtil.isBlockedExtension(name)) throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Không cho phép gửi tệp thực thi (.exe, .bat, .sh, .cmd, .msi)");
    long size = r.fileSizeBytes();
    if (size <= 0 || size > MAX_SIZE.get(r.msgType())) {
      throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Dung lượng tối đa " + (MAX_SIZE.get(r.msgType()) >> 20) + " MB cho loại " + r.msgType());
    }
    if (r.sha256() == null || !SHA256_HEX.matcher(r.sha256().toLowerCase(Locale.ROOT)).matches()) throw ChatService.err(ErrorCode.ERR_CHAT_002, "sha256 không hợp lệ");
    String mime = r.mimeType() == null ? "" : r.mimeType().toLowerCase(Locale.ROOT).trim();
    if (!MagicBytesUtil.isAllowedMime(r.msgType(), mime)) throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Định dạng " + mime + " không hợp lệ cho loại " + r.msgType());
    if ("FILE".equals(r.msgType()) && (mime.isEmpty() || !"FILE".equals(MagicBytesUtil.msgTypeOfMime(mime)))) {
      mime = "application/octet-stream"; // FILE không được "mượn" MIME ảnh/video/âm thanh để lách kiểm tra Magic Bytes
    }
    if ("SOUND".equals(r.msgType()) && r.durationMs() != null && (r.durationMs() < 500 || r.durationMs() > 300_000)) {
      throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Âm thanh phải dài từ 500 ms đến 5 phút");
    }
    long now = TimeUtil.nowMs();
    pending.values().removeIf(x -> x.expiresAtMs() < now);
    if (pending.values().stream().filter(x -> x.userId() == me).count() >= MAX_PENDING_PER_USER) throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Quá nhiều lượt tải lên đang chờ");
    try {
      if (Files.getFileStore(root).getUsableSpace() < size + MIN_FREE_RESERVE) throw ChatService.err(ErrorCode.ERR_SYS_500, "Máy chủ hết dung lượng lưu trữ");
    } catch (IOException e) {
      throw ChatService.sys(e);
    }
    String id = UUID.randomUUID().toString();
    long exp = now + SLOT_TTL_MS;
    pending.put(id, new Slot(id, me, r.msgType(), name, mime, size, r.sha256().toLowerCase(Locale.ROOT), r.durationMs(), r.width(), r.height(), exp));
    return Packet.of(p.requestId(), PacketType.MEDIA_UPLOAD_GRANTED, new Granted(id, exp, convId));
  }

  /** Tên hiển thị: bỏ thư mục, ký tự điều khiển; chỉ để HIỂN THỊ — không bao giờ dùng làm đường dẫn đĩa. */
  static String cleanName(String raw) {
    if (raw == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu originalName");
    String n = raw.replace('\\', '/');
    n = n.substring(n.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").trim();
    if (n.isEmpty() || n.codePointCount(0, n.length()) > 255) throw ChatService.err(ErrorCode.ERR_CHAT_002, "originalName phải từ 1-255 ký tự");
    return n;
  }

  // ------------------------------------------------------------ chia sẻ màn hình (Port 5001, OpCode 0x04/0x05)

  private volatile ScreenShareService screenShare;

  /** ControlServer gắn dịch vụ chia sẻ màn hình vào đây để BinaryMediaServer (cùng giữ MediaService) dùng chung trạng thái phiên. */
  public void setScreenShare(ScreenShareService s) {
    this.screenShare = s;
  }

  /** @throws AuthException ERR_CHAT_002 nếu máy chủ chưa bật chia sẻ màn hình. */
  public ScreenShareService screenShare() {
    ScreenShareService s = screenShare;
    if (s == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Máy chủ chưa bật chia sẻ màn hình");
    return s;
  }

  // ------------------------------------------------------------ Port 5001 helpers

  /** @throws AuthException ERR_MEDIA_003 nếu token sai chữ ký hoặc hết hạn. */
  public long verifyToken(String token) {
    long uid = AuthService.verifyToken(tokenSecret, token, TimeUtil.nowMs());
    if (uid < 0) throw ChatService.err(ErrorCode.ERR_MEDIA_003, "transferToken không hợp lệ hoặc đã hết hạn");
    return uid;
  }

  /** Lấy (và hủy) slot PENDING của đúng user — mỗi slot chỉ dùng được 1 lần. @throws AuthException ERR_MEDIA_004. */
  public Slot claimSlot(String attachmentId, long userId) {
    Slot s = attachmentId == null ? null : pending.get(attachmentId);
    if (s == null || s.userId() != userId || s.expiresAtMs() < TimeUtil.nowMs() || !pending.remove(attachmentId, s)) {
      throw ChatService.err(ErrorCode.ERR_MEDIA_004, "Phiên tải lên không tồn tại hoặc đã hết hạn");
    }
    return s;
  }

  public Path partFile(String attachmentId) {
    return root.resolve("tmp").resolve(attachmentId + ".part");
  }

  /**
   * Gọi sau khi đã nhận đủ byte vào {@code part}: kiểm tra Magic Bytes + SHA-256 → (ảnh) kích thước/thumbnail → ATOMIC_MOVE → ghi DB.
   * Mọi lỗi đều xóa .part và các tệp đã tạo rồi ném AuthException (ERR_MEDIA_001/002, ERR_SYS_500).
   */
  public UploadResult finishUpload(Slot slot, Path part, byte[] head, int headLen, String computedSha256) {
    Path thumb = null;
    Path dest = null;
    boolean ok = false;
    try {
      if (!MagicBytesUtil.matchesType(slot.msgType(), head, headLen)) throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Nội dung tệp không khớp định dạng khai báo");
      if (!computedSha256.equals(slot.sha256())) throw ChatService.err(ErrorCode.ERR_MEDIA_002, "Sai mã SHA-256, vui lòng tải lên lại");

      String mime = "FILE".equals(slot.msgType()) ? slot.mime() : MagicBytesUtil.detect(head, headLen);
      Integer w = slot.width();
      Integer h = slot.height();
      String thumbRel = null;
      if ("IMAGE".equals(slot.msgType())) {
        thumb = root.resolve("thumbs").resolve(slot.attachmentId() + ".jpg");
        int[] wh = processImage(part, thumb);
        if (wh != null) {
          w = wh[0];
          h = wh[1];
          thumbRel = "thumbs/" + slot.attachmentId() + ".jpg";
        } else {
          thumb = null; // định dạng JDK không đọc được (WebP): giữ nguyên, không có thumbnail
        }
      }
      ZonedDateTime t = Instant.now().atZone(ZoneOffset.UTC);
      String rel = dirOf(slot.msgType()) + "/" + t.getYear() + "/" + String.format("%02d", t.getMonthValue()) + "/" + slot.attachmentId();
      dest = root.resolve(rel);
      Files.createDirectories(dest.getParent());
      Files.move(part, dest, StandardCopyOption.ATOMIC_MOVE);
      Attachment a = new Attachment(slot.attachmentId(), null, slot.userId(), slot.originalName(), mime, slot.size(), computedSha256, rel, thumbRel, slot.durationMs(), w, h, TimeUtil.nowMs());
      pool.read(c -> {
        dao.insert(c, a);
        return null;
      });
      ok = true;
      return new UploadResult(w, h, thumbRel != null);
    } catch (IOException | SQLException e) {
      throw ChatService.sys(e);
    } finally {
      if (!ok) {
        quietDelete(part);
        quietDelete(thumb);
        quietDelete(dest);
      }
    }
  }

  /**
   * Đọc kích thước bằng ImageReader TRƯỚC khi decode (chặn Decompression Bomb > 10000x10000 px), rồi decode có subsampling
   * để tiết kiệm RAM và vẽ thumbnail cạnh dài <= 320 px (bilinear, JPEG quality 0.75).
   * @return {width, height} hoặc null nếu JDK không có reader cho định dạng (WebP).
   */
  private static int[] processImage(Path src, Path thumbOut) throws IOException {
    try (ImageInputStream iis = ImageIO.createImageInputStream(src.toFile())) {
      Iterator<ImageReader> it = ImageIO.getImageReaders(iis);
      if (!it.hasNext()) return null;
      ImageReader reader = it.next();
      try {
        reader.setInput(iis, true, true);
        int w = reader.getWidth(0);
        int h = reader.getHeight(0);
        if (w <= 0 || h <= 0 || w > MAX_PIXELS_SIDE || h > MAX_PIXELS_SIDE) {
          throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Ảnh quá lớn (tối đa " + MAX_PIXELS_SIDE + "x" + MAX_PIXELS_SIDE + " px)");
        }
        ImageReadParam prm = reader.getDefaultReadParam();
        int sub = Math.max(1, Math.max(w, h) / (THUMB_MAX * 2)); // vẫn giữ >= 640 px cạnh dài trước khi thu nhỏ
        prm.setSourceSubsampling(sub, sub, 0, 0);
        BufferedImage src0 = reader.read(0, prm);
        double scale = Math.min(1.0, (double) THUMB_MAX / Math.max(w, h));
        int tw = Math.max(1, (int) Math.round(w * scale));
        int th = Math.max(1, (int) Math.round(h * scale));
        BufferedImage out = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
          g.setColor(java.awt.Color.WHITE); // PNG/GIF trong suốt → nền trắng khi nén JPEG
          g.fillRect(0, 0, tw, th);
          g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
          g.drawImage(src0, 0, 0, tw, th, null);
        } finally {
          g.dispose();
        }
        writeJpeg(out, thumbOut);
        return new int[] {w, h};
      } catch (IOException | RuntimeException e) {
        if (e instanceof AuthException ae) throw ae;
        throw ChatService.err(ErrorCode.ERR_MEDIA_001, "Ảnh bị hỏng hoặc không giải mã được");
      } finally {
        reader.dispose();
      }
    }
  }

  private static void writeJpeg(BufferedImage img, Path out) throws IOException {
    ImageWriter jw = ImageIO.getImageWritersByFormatName("jpeg").next();
    try (ImageOutputStream ios = ImageIO.createImageOutputStream(out.toFile())) {
      ImageWriteParam wp = jw.getDefaultWriteParam();
      wp.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
      wp.setCompressionQuality(0.75f);
      jw.setOutput(ios);
      jw.write(null, new IIOImage(img, null, null), wp);
    } finally {
      jw.dispose();
    }
  }

  /** Kiểm tra quyền (chống IDOR) rồi trả tệp gốc hoặc thumbnail. @throws AuthException ERR_MEDIA_004 (không có tệp) / ERR_CHAT_001 (không phải thành viên). */
  public Download openDownload(long userId, String attachmentId, boolean thumb) {
    AttachmentDAO.Access acc;
    try {
      acc = pool.read(c -> dao.findForUser(c, attachmentId == null ? "" : attachmentId, userId)).orElseThrow(() -> ChatService.err(ErrorCode.ERR_MEDIA_004, "Không tìm thấy tệp"));
    } catch (SQLException e) {
      throw ChatService.sys(e);
    }
    if (!acc.allowed()) throw ChatService.err(ErrorCode.ERR_CHAT_001, "Bạn không thuộc hội thoại chứa tệp này");
    Attachment a = acc.attachment();
    String rel = thumb ? a.thumbnailPath() : a.storagePath();
    if (rel == null) throw ChatService.err(ErrorCode.ERR_MEDIA_004, "Tệp không có bản xem trước");
    Path f = root.resolve(rel).normalize();
    if (!f.startsWith(root) || !Files.isRegularFile(f)) throw ChatService.err(ErrorCode.ERR_MEDIA_004, "Tệp không còn trên máy chủ");
    try {
      long size = Files.size(f);
      String sha;
      if (thumb) {
        try (java.io.InputStream in = Files.newInputStream(f)) {
          sha = com.zalochat.shared.util.HashUtil.sha256Hex(in);
        }
      } else {
        sha = a.sha256Checksum();
      }
      return new Download(f, size, sha, !thumb && MagicBytesUtil.MP4.equals(a.mimeType()) && size > BIG_VIDEO_BYTES);
    } catch (IOException e) {
      throw ChatService.sys(e);
    }
  }

  // ------------------------------------------------------------------- cleanup

  /** Xóa slot hết hạn, .part cũ quá 1 giờ trong storage/tmp và bản ghi message_attachments mồ côi (message_id IS NULL) quá 1 giờ. @return số bản ghi mồ côi đã xóa. */
  public int cleanup(long nowMs) {
    pending.values().removeIf(s -> s.expiresAtMs() < nowMs);
    try (DirectoryStream<Path> ds = Files.newDirectoryStream(root.resolve("tmp"))) {
      for (Path p : ds) {
        if (Files.getLastModifiedTime(p).toMillis() < nowMs - STALE_MS) quietDelete(p);
      }
    } catch (IOException e) {
      log.warn("Không quét được storage/tmp: {}", e.toString());
    }
    int removed = 0;
    try {
      while (true) {
        List<Attachment> batch = pool.read(c -> dao.findOrphans(c, nowMs - STALE_MS, 200));
        int n = 0;
        for (Attachment a : batch) {
          if (pool.read(c -> dao.deleteOrphan(c, a.attachmentId()))) { // chỉ xóa file khi bản ghi còn mồ côi (chưa kịp gắn tin)
            quietDelete(resolveSafe(a.storagePath()));
            quietDelete(resolveSafe(a.thumbnailPath()));
            n++;
          }
        }
        removed += n;
        if (n == 0 || batch.size() < 200) break;
      }
    } catch (SQLException e) {
      log.warn("Dọn tệp mồ côi lỗi: {}", e.toString());
    }
    return removed;
  }

  private Path resolveSafe(String rel) {
    if (rel == null) return null;
    Path f = root.resolve(rel).normalize();
    return f.startsWith(root) ? f : null;
  }

  private static String dirOf(String msgType) {
    return switch (msgType) {
      case "IMAGE" -> "images";
      case "VIDEO" -> "videos";
      case "SOUND" -> "audio";
      default -> "files";
    };
  }

  private static void quietDelete(Path p) {
    if (p == null) return;
    try {
      Files.deleteIfExists(p);
    } catch (IOException e) {
      log.warn("Không xóa được {}: {}", p.getFileName(), e.toString());
    }
  }

  @Override
  public void close() {
    janitor.shutdownNow();
  }
}
