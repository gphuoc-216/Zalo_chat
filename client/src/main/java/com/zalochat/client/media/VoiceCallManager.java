package com.zalochat.client.media;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;

/**
 * Thoại 1-1 thời gian thực qua UDP (không qua Server). Mỗi khung = 20 ms PCM 16 kHz / 16-bit / mono (640 byte) + header 12 byte
 * [magic int32 | seq int32 | timestamp ms int32]. Nhận: bỏ gói sai magic, gói trễ/đảo/trùng {@code seq}; jitter buffer nhẹ (đợi 3 khung rồi mới phát).
 * Micro/loa được trừu tượng hóa bằng {@link Devices} để test chạy được không cần phần cứng. Mọi tài nguyên đóng trong {@code finally}; {@link #close()} idempotent.
 */
public final class VoiceCallManager implements AutoCloseable {

  public static final AudioFormat FORMAT = new AudioFormat(16000.0f, 16, 1, true, false);
  public static final int FRAME_BYTES = 640; // 20 ms
  public static final int HEADER_BYTES = 12;
  public static final int MAGIC = 0x5A564F43; // "ZVOC"
  static final int JITTER_FRAMES = 3;
  static final int MAX_QUEUED_FRAMES = 8;

  public interface Mic {
    /** Blocking tới khi đủ {@code len} byte (khoảng 20 ms với len = 640). */
    int read(byte[] b, int off, int len) throws IOException;

    void close();
  }

  public interface Speaker {
    void write(byte[] b, int off, int len);

    void close();
  }

  public interface Devices {
    Mic openMic() throws LineUnavailableException;

    Speaker openSpeaker() throws LineUnavailableException;
  }

  /** Micro/loa thật qua javax.sound.sampled (TargetDataLine / SourceDataLine). */
  public static Devices systemDevices() {
    return new Devices() {
      @Override
      public Mic openMic() throws LineUnavailableException {
        TargetDataLine line = open(TargetDataLine.class);
        return new Mic() {
          @Override
          public int read(byte[] b, int off, int len) {
            return line.read(b, off, len);
          }

          @Override
          public void close() {
            line.stop();
            line.close();
          }
        };
      }

      @Override
      public Speaker openSpeaker() throws LineUnavailableException {
        SourceDataLine line = open(SourceDataLine.class);
        return new Speaker() {
          @Override
          public void write(byte[] b, int off, int len) {
            line.write(b, off, len);
          }

          @Override
          public void close() {
            line.stop();
            line.close();
          }
        };
      }

      private <L extends javax.sound.sampled.Line> L open(Class<L> type) throws LineUnavailableException {
        DataLine.Info info = new DataLine.Info(type, FORMAT);
        if (!AudioSystem.isLineSupported(info)) throw new LineUnavailableException("Thiết bị âm thanh không hỗ trợ định dạng 16 kHz mono");
        try {
          L line = type.cast(AudioSystem.getLine(info));
          if (line instanceof TargetDataLine t) {
            t.open(FORMAT);
            t.start();
          } else if (line instanceof SourceDataLine s) {
            s.open(FORMAT);
            s.start();
          }
          return line;
        } catch (IllegalArgumentException | SecurityException e) {
          throw new LineUnavailableException(String.valueOf(e.getMessage()));
        }
      }
    };
  }

  private final Devices devices;
  private final Consumer<String> onError;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final AtomicBoolean failed = new AtomicBoolean();
  private final LinkedBlockingDeque<byte[]> jitter = new LinkedBlockingDeque<>();
  private final AtomicLong sent = new AtomicLong();
  private final AtomicLong received = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private volatile boolean muted;
  private volatile DatagramSocket socket;
  private volatile Thread captureThread;
  private volatile Thread receiveThread;
  private volatile Thread playThread;

  /** @param onError nhận thông báo lỗi thân thiện (gọi từ luồng nền, tối đa 1 lần); khi đó manager đã tự đóng — UI nên gửi CALL_END. */
  public VoiceCallManager(Devices devices, Consumer<String> onError) {
    this.devices = devices;
    this.onError = onError;
  }

  /** Mở DatagramSocket(0) (cổng ngẫu nhiên → nhiều client chạy được trên cùng một máy). @return cổng UDP để gửi qua CALL_INVITE / CALL_ACCEPT. */
  public int open() throws IOException {
    if (closed.get()) throw new IOException("Cuộc gọi đã kết thúc");
    DatagramSocket s = new DatagramSocket(0);
    socket = s;
    if (closed.get()) { // close() chạy xen giữa: đừng để rò socket
      s.close();
      throw new IOException("Cuộc gọi đã kết thúc");
    }
    return s.getLocalPort();
  }

  /**
   * Mở micro + loa rồi bắt đầu gửi/nhận tới {@code peerIp:peerPort}. Không có thiết bị / sai địa chỉ → gọi {@code onError} và tự đóng.
   * @return false nếu không bắt đầu được.
   */
  public boolean start(String peerIp, int peerPort) {
    DatagramSocket s = socket;
    if (s == null || closed.get()) return false;
    InetAddress peer;
    try {
      peer = InetAddress.getByName(peerIp);
    } catch (IOException e) {
      fail("Địa chỉ của người nghe không hợp lệ");
      return false;
    }
    Mic mic = null;
    Speaker spk = null;
    try {
      mic = devices.openMic();
      spk = devices.openSpeaker();
    } catch (LineUnavailableException | RuntimeException e) {
      if (mic != null) mic.close();
      if (spk != null) spk.close();
      fail("Không mở được micro hoặc loa. Hãy cắm thiết bị âm thanh hoặc đóng ứng dụng đang dùng chúng rồi gọi lại.");
      return false;
    }
    Mic fm = mic;
    Speaker fs = spk;
    captureThread = thread("voice-capture", () -> captureLoop(s, fm, peer, peerPort));
    receiveThread = thread("voice-receive", () -> receiveLoop(s));
    playThread = thread("voice-playback", () -> playLoop(fs));
    return true;
  }

  public void setMuted(boolean muted) {
    this.muted = muted;
  }

  public boolean isMuted() {
    return muted;
  }

  public long framesSent() {
    return sent.get();
  }

  public long framesReceived() {
    return received.get();
  }

  public long framesDropped() {
    return dropped.get();
  }

  // --------------------------------------------------------------------- loops

  private void captureLoop(DatagramSocket s, Mic mic, InetAddress peer, int peerPort) {
    byte[] pcm = new byte[FRAME_BYTES];
    byte[] pkt = new byte[HEADER_BYTES + FRAME_BYTES];
    long t0 = System.nanoTime();
    int seq = 0;
    try {
      while (!closed.get()) {
        int n = mic.read(pcm, 0, FRAME_BYTES);
        if (n < FRAME_BYTES) {
          if (n < 0) break;
          continue;
        }
        int thisSeq = seq++;
        if (muted) continue; // vẫn đọc micro để giữ nhịp 20 ms; seq nhảy cóc là bình thường
        ByteBuffer.wrap(pkt).putInt(MAGIC).putInt(thisSeq).putInt((int) ((System.nanoTime() - t0) / 1_000_000)).put(pcm, 0, FRAME_BYTES);
        try {
          s.send(new DatagramPacket(pkt, pkt.length, peer, peerPort));
          sent.incrementAndGet();
        } catch (IOException e) {
          if (closed.get()) break; // Windows có thể báo lỗi tạm khi đối phương vừa đóng cổng: bỏ qua, không dừng cuộc gọi
        }
      }
    } catch (IOException e) {
      if (!closed.get()) fail("Micro bị ngắt giữa chừng");
    } finally {
      mic.close();
    }
  }

  private void receiveLoop(DatagramSocket s) {
    byte[] buf = new byte[1500];
    DatagramPacket dp = new DatagramPacket(buf, buf.length);
    boolean any = false;
    int last = 0;
    // shortcut: không lọc theo IP nguồn (NAT/VPN có thể đổi địa chỉ), chỉ nhận gói đúng magic + seq mới; nâng cấp khi cần chống chèn âm thanh trong LAN
    while (!closed.get()) {
      try {
        dp.setLength(buf.length);
        s.receive(dp);
      } catch (SocketException e) {
        if (closed.get() || s.isClosed()) return;
        continue; // Windows: "connection reset" sau khi gửi tới cổng đã đóng — bỏ qua và nhận tiếp
      } catch (IOException e) {
        if (closed.get()) return;
        continue;
      }
      if (dp.getLength() != HEADER_BYTES + FRAME_BYTES) continue;
      ByteBuffer bb = ByteBuffer.wrap(buf, 0, dp.getLength());
      if (bb.getInt() != MAGIC) continue;
      int seq = bb.getInt();
      if (any && seq - last <= 0) { // gói trễ / đảo / trùng
        dropped.incrementAndGet();
        continue;
      }
      any = true;
      last = seq;
      byte[] frame = new byte[FRAME_BYTES];
      System.arraycopy(buf, HEADER_BYTES, frame, 0, FRAME_BYTES);
      jitter.addLast(frame);
      while (jitter.size() > MAX_QUEUED_FRAMES) jitter.pollFirst(); // quá trễ: giữ độ trễ thấp bằng cách bỏ khung cũ
      received.incrementAndGet();
    }
  }

  private void playLoop(Speaker spk) {
    boolean primed = false;
    try {
      while (!closed.get()) {
        if (!primed) {
          if (jitter.size() >= JITTER_FRAMES) primed = true;
          else {
            Thread.sleep(5);
            continue;
          }
        }
        byte[] f = jitter.poll(60, TimeUnit.MILLISECONDS);
        if (f == null) { // hụt gói: đợi đệm đầy lại rồi mới phát tiếp
          primed = false;
          continue;
        }
        spk.write(f, 0, FRAME_BYTES);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      spk.close();
    }
  }

  // --------------------------------------------------------------------- close

  private void fail(String message) {
    if (failed.compareAndSet(false, true)) {
      close();
      if (onError != null) onError.accept(message);
    }
  }

  /** Đóng socket + dừng các luồng; micro/loa được đóng trong finally của từng luồng. Idempotent. */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    DatagramSocket s = socket;
    if (s != null) s.close(); // đánh thức receive()
    for (Thread t : new Thread[] {captureThread, receiveThread, playThread}) {
      if (t == null || t == Thread.currentThread()) continue;
      t.interrupt();
      try {
        t.join(800);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    jitter.clear();
  }

  private static Thread thread(String name, Runnable r) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    t.start();
    return t;
  }
}
