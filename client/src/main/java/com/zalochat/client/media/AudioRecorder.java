package com.zalochat.client.media;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleConsumer;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Ghi âm từ micro: PCM 16 kHz / 16-bit / mono → WAV. Tối đa 5 phút (tự dừng), dưới 500 ms thì tự hủy. */
public final class AudioRecorder {

  public static final AudioFormat FORMAT = new AudioFormat(16000.0f, 16, 1, true, false);
  public static final int MAX_MS = 300_000;
  public static final int MIN_MS = 500;

  public record Result(Path wavFile, int durationMs) {}

  private static final Logger log = LoggerFactory.getLogger(AudioRecorder.class);
  private static final int BYTES_PER_SEC = 32_000;

  private final AtomicBoolean running = new AtomicBoolean(false);
  private TargetDataLine line;
  private Thread worker;
  private Path raw;
  private volatile long bytes;

  /**
   * @param onLevel nhận biên độ RMS 0..1 mỗi ~50 ms (gọi trên luồng ghi âm — UI phải Platform.runLater)
   * @param onLimit gọi (trên luồng ghi âm) khi chạm 5 phút và đã tự dừng thu; sau đó vẫn phải gọi {@link #stop()} để lấy tệp
   * @throws ClientMediaException ERR_MEDIA_004 khi không có micro / micro đang bị chiếm / bị chặn quyền
   */
  public synchronized void start(DoubleConsumer onLevel, Runnable onLimit) throws ClientMediaException {
    if (running.get()) throw new IllegalStateException("Đang ghi âm");
    DataLine.Info info = new DataLine.Info(TargetDataLine.class, FORMAT);
    try {
      if (!AudioSystem.isLineSupported(info)) throw new ClientMediaException("ERR_MEDIA_004", "Không tìm thấy micro. Hãy cắm micro hoặc cấp quyền truy cập rồi thử lại.");
      line = (TargetDataLine) AudioSystem.getLine(info);
      line.open(FORMAT);
      raw = Files.createTempFile("zalochat-rec-", ".pcm");
    } catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
      throw new ClientMediaException("ERR_MEDIA_004", "Micro đang được ứng dụng khác sử dụng hoặc không khả dụng.");
    } catch (IOException e) {
      line.close(); // đã mở micro nhưng không tạo được tệp tạm: trả micro lại
      line = null;
      throw new ClientMediaException("ERR_MEDIA_004", "Không tạo được tệp tạm để ghi âm: " + e.getMessage());
    }
    bytes = 0;
    running.set(true);
    TargetDataLine l = line;
    Path rawFile = raw;
    l.start();
    worker = new Thread(() -> capture(l, rawFile, onLevel, onLimit), "audio-recorder");
    worker.setDaemon(true);
    worker.start();
  }

  private void capture(TargetDataLine l, Path rawFile, DoubleConsumer onLevel, Runnable onLimit) {
    byte[] buf = new byte[1600]; // 50 ms
    try (OutputStream out = Files.newOutputStream(rawFile)) {
      while (running.get()) {
        int n = l.read(buf, 0, buf.length);
        if (n <= 0) continue;
        out.write(buf, 0, n);
        bytes += n;
        onLevel.accept(rms(buf, n));
        if (bytes >= (long) MAX_MS / 1000 * BYTES_PER_SEC) {
          running.set(false);
          onLimit.run();
        }
      }
    } catch (IOException e) {
      log.warn("Ghi âm lỗi: {}", e.toString());
      running.set(false);
    } finally {
      l.stop();
      l.close(); // luôn trả micro lại cho hệ điều hành
    }
  }

  private static double rms(byte[] b, int n) {
    double sum = 0;
    int samples = n / 2;
    for (int i = 0; i < samples; i++) {
      short s = (short) ((b[2 * i] & 0xFF) | (b[2 * i + 1] << 8));
      sum += (double) s * s;
    }
    return samples == 0 ? 0 : Math.min(1.0, Math.sqrt(sum / samples) / 32768.0 * 4); // *4: giọng nói thường nhỏ hơn nhiều so với full-scale
  }

  public boolean isRecording() {
    return running.get();
  }

  /** Dừng và xuất WAV. Blocking (chờ luồng ghi kết thúc) — gọi từ luồng nền. @return null nếu ngắn hơn 500 ms (đã hủy, không để lại tệp). */
  public synchronized Result stop() throws IOException {
    finishCapture();
    Path rawFile = raw;
    raw = null;
    if (rawFile == null) return null;
    try {
      long size = Files.size(rawFile);
      int durationMs = (int) (size * 1000 / BYTES_PER_SEC);
      if (durationMs < MIN_MS) return null;
      Path wav = Files.createTempFile("zalochat-voice-", ".wav");
      try (InputStream in = Files.newInputStream(rawFile);
          AudioInputStream ais = new AudioInputStream(in, FORMAT, size / FORMAT.getFrameSize())) {
        AudioSystem.write(ais, AudioFileFormat.Type.WAVE, wav.toFile());
      }
      return new Result(wav, durationMs);
    } finally {
      Files.deleteIfExists(rawFile);
    }
  }

  /** Hủy bỏ bản ghi, xóa mọi tệp tạm. */
  public synchronized void cancel() {
    finishCapture();
    try {
      if (raw != null) Files.deleteIfExists(raw);
    } catch (IOException e) {
      log.debug("xóa tệp ghi âm tạm: {}", e.toString());
    }
    raw = null;
  }

  private void finishCapture() {
    running.set(false);
    Thread w = worker;
    worker = null;
    if (w != null) {
      try {
        w.join(3_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    TargetDataLine l = line;
    line = null;
    if (l != null && l.isOpen()) {
      l.stop();
      l.close();
    }
  }
}
