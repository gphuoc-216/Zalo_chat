package com.zalochat.client.media;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingDeque;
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
 * Thoại thời gian thực qua UDP (không qua Server): 1-1 hoặc nhóm (mesh — gửi mỗi khung tới mọi người, trộn tiếng các nguồn khi phát). Mỗi khung = 20 ms PCM 16 kHz / 16-bit / mono (640 byte) + header 12 byte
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
  /** Một nguồn âm thanh (theo địa chỉ IP:cổng gửi tới): seq + jitter buffer riêng. */
  private static final class Stream {
    final LinkedBlockingDeque<byte[]> jitter = new LinkedBlockingDeque<>();
    boolean any;
    int last;
    volatile boolean primed;
  }

  private final Map<SocketAddress, Stream> streams = new ConcurrentHashMap<>();
  private final List<InetSocketAddress> peers = new CopyOnWriteArrayList<>();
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
    try {
      return start(List.of(new InetSocketAddress(InetAddress.getByName(peerIp), peerPort)));
    } catch (IOException e) {
      fail("Địa chỉ của người nghe không hợp lệ");
      return false;
    }
  }

  /** Bắt đầu cuộc gọi nhóm với danh sách người nhận ban đầu (có thể rỗng: ngồi chờ người khác vào). */
  public boolean start(List<InetSocketAddress> initialPeers) {
    DatagramSocket s = socket;
    if (s == null || closed.get()) return false;
    peers.clear();
    peers.addAll(initialPeers);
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
    captureThread = thread("voice-capture", () -> captureLoop(s, fm));
    receiveThread = thread("voice-receive", () -> receiveLoop(s));
    playThread = thread("voice-playback", () -> playLoop(fs));
    return true;
  }

  /**
   * Cập nhật danh sách người nhận khi có người vào/rời phòng. Không xóa nguồn nhận theo danh sách này: địa chỉ Server thấy có thể khác địa chỉ
   * gói UDP đến (NAT, cùng máy); nguồn của người đã rời chỉ còn đệm rỗng nên không phát gì.
   */
  public void setPeers(List<InetSocketAddress> next) {
    peers.retainAll(next);
    for (InetSocketAddress a : next) if (!peers.contains(a)) peers.add(a);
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

  private void captureLoop(DatagramSocket s, Mic mic) {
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
        for (InetSocketAddress peer : peers) {
          try {
            s.send(new DatagramPacket(pkt, pkt.length, peer));
            sent.incrementAndGet();
          } catch (IOException e) {
            if (closed.get()) break; // Windows có thể báo lỗi tạm khi đối phương vừa đóng cổng: bỏ qua, không dừng cuộc gọi
          }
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
      if (streams.size() > 32 && !streams.containsKey(dp.getSocketAddress())) continue; // chặn tràn bộ nhớ do gói rác từ nhiều nguồn
      Stream st = streams.computeIfAbsent(dp.getSocketAddress(), k -> new Stream());
      if (st.any && seq - st.last <= 0) { // gói trễ / đảo / trùng
        dropped.incrementAndGet();
        continue;
      }
      st.any = true;
      st.last = seq;
      byte[] frame = new byte[FRAME_BYTES];
      System.arraycopy(buf, HEADER_BYTES, frame, 0, FRAME_BYTES);
      st.jitter.addLast(frame);
      while (st.jitter.size() > MAX_QUEUED_FRAMES) st.jitter.pollFirst(); // quá trễ: giữ độ trễ thấp bằng cách bỏ khung cũ
      received.incrementAndGet();
    }
  }

  /** Mỗi vòng lấy 1 khung từ mọi nguồn đã đủ đệm, cộng mẫu (cắt ngưỡng 16-bit) rồi phát; loa chặn ghi nên tự giữ nhịp 20 ms. */
  private void playLoop(Speaker spk) {
    int[] acc = new int[FRAME_BYTES / 2];
    byte[] out = new byte[FRAME_BYTES];
    try {
      while (!closed.get()) {
        int mixed = 0;
        java.util.Arrays.fill(acc, 0);
        for (Stream st : streams.values()) {
          if (!st.primed) {
            if (st.jitter.size() >= JITTER_FRAMES) st.primed = true;
            else continue;
          }
          byte[] f = st.jitter.pollFirst();
          if (f == null) { // hụt gói: đợi đệm đầy lại rồi mới phát tiếp nguồn này
            st.primed = false;
            continue;
          }
          for (int i = 0; i < acc.length; i++) acc[i] += (short) ((f[2 * i] & 0xFF) | (f[2 * i + 1] << 8)); // PCM little-endian
          mixed++;
        }
        if (mixed == 0) {
          Thread.sleep(5);
          continue;
        }
        for (int i = 0; i < acc.length; i++) {
          int v = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, acc[i]));
          out[2 * i] = (byte) v;
          out[2 * i + 1] = (byte) (v >> 8);
        }
        spk.write(out, 0, FRAME_BYTES);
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
    streams.clear();
  }

  private static Thread thread(String name, Runnable r) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    t.start();
    return t;
  }
}
