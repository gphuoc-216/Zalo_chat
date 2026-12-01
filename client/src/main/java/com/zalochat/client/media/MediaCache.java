package com.zalochat.client.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Disk cache ~/.zalochat/cache/{thumbs,videos,audio,images}; thumbnail được khử trùng lặp (1 attachmentId = 1 lần tải) và giới hạn 200 MB (LRU). */
public final class MediaCache {

  /** Việc tải về {@code target} (ghi trọn tệp vào đó). */
  @FunctionalInterface
  public interface Fetcher {
    void fetch(Path target) throws Exception;
  }

  private static final Logger log = LoggerFactory.getLogger(MediaCache.class);
  private static final long THUMB_LIMIT_BYTES = 200L << 20;
  private static final MediaCache DEFAULT = new MediaCache(Path.of(System.getProperty("user.home"), ".zalochat", "cache"));

  private final Path root;
  private final ConcurrentHashMap<String, CompletableFuture<Path>> inflight = new ConcurrentHashMap<>();
  private final ExecutorService pool =
      Executors.newFixedThreadPool(
          4,
          r -> {
            Thread t = new Thread(r, "media-cache");
            t.setDaemon(true);
            return t;
          });

  public MediaCache(Path root) {
    this.root = root;
  }

  public static MediaCache get() {
    return DEFAULT;
  }

  /** attachmentId do server cấp (UUID) nhưng vẫn lọc để không thể thoát khỏi thư mục cache. */
  private static String safe(String id) {
    if (id == null || !id.matches("[0-9A-Za-z-]{1,64}")) throw new IllegalArgumentException("attachmentId không hợp lệ");
    return id;
  }

  public Path thumbFile(String id) {
    return root.resolve("thumbs").resolve(safe(id) + ".jpg");
  }

  public Path videoFile(String id) {
    return root.resolve("videos").resolve(safe(id) + ".mp4");
  }

  public Path audioFile(String id, String ext) {
    return root.resolve("audio").resolve(safe(id) + ext);
  }

  /** Ảnh gốc đã tải để xem Lightbox. */
  public Path imageFile(String id) {
    return root.resolve("images").resolve(safe(id));
  }

  /** Tệp đính kèm mở xem trực tiếp (PDF, tài liệu...); tên tệp đã lọc ký tự cấm để tránh path traversal. */
  public Path docFile(String id, String fileName) {
    String clean = fileName == null ? "tep" : fileName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
    if (clean.isEmpty() || ".".equals(clean) || "..".equals(clean)) clean = "tep";
    return root.resolve("files").resolve(safe(id) + "_" + clean);
  }

  /** Thumbnail: có sẵn trên đĩa thì dùng ngay, ngược lại tải 1 lần dù nhiều bong bóng cùng yêu cầu. */
  public CompletableFuture<Path> thumbnail(String id, Fetcher fetcher) {
    Path f = thumbFile(id);
    if (Files.isRegularFile(f)) {
      touch(f);
      return CompletableFuture.completedFuture(f);
    }
    CompletableFuture<Path> mine = new CompletableFuture<>();
    CompletableFuture<Path> prev = inflight.putIfAbsent(id, mine);
    if (prev != null) return prev;
    pool.execute(
        () -> {
          try {
            Files.createDirectories(f.getParent());
            fetcher.fetch(f);
            trimThumbs();
            mine.complete(f);
          } catch (Throwable t) {
            mine.completeExceptionally(t);
          } finally {
            inflight.remove(id);
          }
        });
    return mine;
  }

  private static void touch(Path f) {
    try {
      Files.setLastModifiedTime(f, FileTime.fromMillis(System.currentTimeMillis())); // LRU: lần dùng gần nhất
    } catch (IOException e) {
      log.debug("touch {}: {}", f.getFileName(), e.toString());
    }
  }

  private void trimThumbs() {
    Path dir = root.resolve("thumbs");
    try (Stream<Path> s = Files.list(dir)) {
      List<Path> files = s.filter(p -> p.toString().endsWith(".jpg")).sorted(Comparator.comparingLong(MediaCache::mtime)).toList();
      long total = files.stream().mapToLong(MediaCache::size).sum();
      for (Path p : files) {
        if (total <= THUMB_LIMIT_BYTES) break;
        total -= size(p);
        Files.deleteIfExists(p);
      }
    } catch (IOException e) {
      log.debug("trim thumbs: {}", e.toString());
    }
  }

  private static long mtime(Path p) {
    try {
      return Files.getLastModifiedTime(p).toMillis();
    } catch (IOException e) {
      return 0;
    }
  }

  private static long size(Path p) {
    try {
      return Files.size(p);
    } catch (IOException e) {
      return 0;
    }
  }
}
