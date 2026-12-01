package com.zalochat.client.media;

import com.github.sarxos.webcam.Webcam;
import java.awt.Dimension;
import java.awt.image.BufferedImage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Đọc webcam cho Video Call: 320x240, ~10 khung/giây, nén JPEG (dùng lại {@link ScreenShareManager#encodeJpeg}) rồi đưa cho {@code onFrame}
 * (luồng nền "camera-capture"). Không có camera / camera đang bị app khác dùng → {@code onError} 1 lần, cuộc gọi vẫn tiếp tục bằng tiếng.
 * {@link #close()} idempotent, luôn đóng camera trong finally để đèn camera tắt.
 */
public final class CameraCapture implements AutoCloseable {

  public static final int FPS = 10;
  public static final int WIDTH = 320;
  public static final float JPEG_QUALITY = 0.55f;

  private final Consumer<byte[]> onFrame;
  private final Consumer<String> onError;
  private final AtomicBoolean closed = new AtomicBoolean();
  private volatile boolean paused;
  private Thread thread;

  public CameraCapture(Consumer<byte[]> onFrame, Consumer<String> onError) {
    this.onFrame = onFrame;
    this.onError = onError;
  }

  public void start() {
    thread = new Thread(this::loop, "camera-capture");
    thread.setDaemon(true);
    thread.start();
  }

  /** Tắt camera tạm thời (nút "Tắt camera"): ngừng gửi khung, camera vẫn mở để bật lại nhanh. */
  public void setPaused(boolean paused) {
    this.paused = paused;
  }

  private void loop() {
    Webcam cam = null;
    try {
      cam = Webcam.getDefault(3_000);
      if (cam == null) {
        onError.accept("Không tìm thấy camera - cuộc gọi chỉ có tiếng");
        return;
      }
      Dimension want = new Dimension(WIDTH, 240);
      for (Dimension d : cam.getViewSizes()) if (d.equals(want)) cam.setViewSize(want); // không hỗ trợ 320x240 thì giữ cỡ mặc định
      if (!cam.open()) {
        onError.accept("Không mở được camera (có thể ứng dụng khác đang dùng)");
        return;
      }
      while (!closed.get()) {
        long t0 = System.nanoTime();
        if (!paused) {
          BufferedImage img = cam.getImage();
          if (img != null) onFrame.accept(ScreenShareManager.encodeJpeg(img, WIDTH, JPEG_QUALITY));
        }
        long sleep = 1000 / FPS - (System.nanoTime() - t0) / 1_000_000;
        if (sleep > 0) Thread.sleep(sleep);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) { // TimeoutException, lỗi driver...
      if (!closed.get()) onError.accept("Camera bị lỗi - cuộc gọi chỉ có tiếng");
    } finally {
      if (cam != null) cam.close();
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    Thread t = thread;
    if (t != null && t != Thread.currentThread()) {
      t.interrupt();
      try {
        t.join(1_500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
