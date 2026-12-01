package com.zalochat.client.media;

import com.zalochat.client.network.TlsBinaryClient;
import java.awt.AWTException;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * Người trình chiếu: chụp màn hình 6 FPS, thu nhỏ giữ tỷ lệ (rộng tối đa 1280 px), nén JPEG chất lượng 0.60 rồi đẩy lên Port 5001
 * (OpCode 0x04). Nguồn khung hình có thể thay ({@link FrameSource}) để test chạy trong môi trường headless. {@link #close()} idempotent.
 */
public final class ScreenShareManager implements AutoCloseable {

  // [ÔN TẬP] 6 khung / giây
  public static final int FPS = 6;
  public static final long FRAME_INTERVAL_MS = 1000 / FPS; // ~166 ms
  // [ÔN TẬP] Thu nhỏ tối đa rộng 1280 px
  public static final int MAX_WIDTH = 1280;
  // [ÔN TẬP] Chất lượng JPEG 60%
  public static final float JPEG_QUALITY = 0.60f;

  @FunctionalInterface
  public interface FrameSource {
    BufferedImage capture() throws Exception;
  }

  /** Chụp toàn bộ màn hình chính bằng java.awt.Robot. @throws IOException nếu máy không có màn hình / không cho chụp (headless, quyền hệ điều hành). */
  public static FrameSource robotSource() throws IOException {
    try {
      Robot robot = new Robot();
      return () -> {
        Dimension d = Toolkit.getDefaultToolkit().getScreenSize();
        // [ÔN TẬP] Chụp toàn màn hình bằng java.awt.Robot
        return robot.createScreenCapture(new Rectangle(d));
      };
    } catch (AWTException | RuntimeException e) { // HeadlessException là RuntimeException
      throw new IOException("Máy này không cho phép chụp màn hình để chia sẻ", e);
    }
  }

  /** Thu nhỏ (nếu rộng hơn {@code maxWidth}, giữ tỷ lệ) và nén JPEG với {@code quality} (0..1). */
  public static byte[] encodeJpeg(BufferedImage src, int maxWidth, float quality) throws IOException {
    BufferedImage rgb = src;
    int w = src.getWidth();
    int h = src.getHeight();
    if (w > maxWidth) {
      h = Math.max(1, (int) Math.round(h * (double) maxWidth / w));
      w = maxWidth;
    }
    if (w != src.getWidth() || src.getType() != BufferedImage.TYPE_INT_RGB) { // JPEG không có kênh alpha
      rgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
      Graphics2D g = rgb.createGraphics();
      try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, w, h, null);
      } finally {
        g.dispose();
      }
    }
    ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
    try {
      ImageWriteParam p = writer.getDefaultWriteParam();
      p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
      p.setCompressionQuality(quality);
      ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
      try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(bos)) {
        writer.setOutput(ios);
        writer.write(null, new IIOImage(rgb, null, null), p);
      }
      return bos.toByteArray();
    } finally {
      writer.dispose();
    }
  }

  private final TlsBinaryClient.ScreenPush push;
  private final FrameSource source;
  private final Consumer<String> onError;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final AtomicLong framesSent = new AtomicLong();
  private volatile Consumer<byte[]> onFrame;
  private Thread thread;

  /** @param onError nhận thông báo lỗi (luồng nền, tối đa 1 lần) khi đẩy khung hình thất bại; manager đã tự đóng — UI nên gửi SCREEN_SHARE_STOP. */
  public ScreenShareManager(TlsBinaryClient.ScreenPush push, FrameSource source, Consumer<String> onError) {
    this.push = push;
    this.source = source;
    this.onError = onError;
  }

  /** Nhận chính khung JPEG vừa gửi (đã thu nhỏ + nén) để hiện xem trước tại máy người phát, không phải tải ngược từ Server. Gọi trên luồng chụp. */
  public void setOnFrame(Consumer<byte[]> onFrame) {
    this.onFrame = onFrame;
  }

  public void start() {
    thread = new Thread(this::loop, "screen-capture");
    thread.setDaemon(true);
    thread.start();
  }

  public long framesSent() {
    return framesSent.get();
  }

  private void loop() {
    try {
      while (!closed.get()) {
        long t0 = System.nanoTime();
        // [ÔN TẬP] Chụp + thu nhỏ + nén JPEG
        byte[] jpeg = encodeJpeg(source.capture(), MAX_WIDTH, JPEG_QUALITY);
        // [ÔN TẬP] Gửi lên Server qua Port 5001
        push.send(jpeg);
        framesSent.incrementAndGet();
        Consumer<byte[]> cb = onFrame;
        // [ÔN TẬP] Đưa CÙNG khung đó cho cửa sổ PiP (không tải lại từ Server)
        if (cb != null) cb.accept(jpeg);
        // [ÔN TẬP] Ngủ phần thời gian còn lại để giữ đúng 6 FPS
        long sleep = FRAME_INTERVAL_MS - (System.nanoTime() - t0) / 1_000_000;
        if (sleep > 0) Thread.sleep(sleep);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      if (!closed.get() && onError != null) {
        closed.set(true);
        onError.accept("Chia sẻ màn hình bị gián đoạn: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
      }
    } finally {
      push.close();
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    Thread t = thread;
    if (t != null && t != Thread.currentThread()) {
      t.interrupt();
      try {
        t.join(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    push.close();
  }
}
