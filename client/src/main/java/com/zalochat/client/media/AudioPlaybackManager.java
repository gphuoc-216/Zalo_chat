package com.zalochat.client.media;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.LineEvent;
import javax.sound.sampled.UnsupportedAudioFileException;

/**
 * Singleton: tại một thời điểm chỉ có MỘT âm thanh phát. {@code Clip} cho .wav, JavaFX {@code MediaPlayer} cho .mp3
 * (và .wav mà Clip không mở được). Listener được gọi từ luồng nền — UI phải bọc Platform.runLater.
 */
public final class AudioPlaybackManager {

  public interface Listener {
    void onState(boolean playing);

    /** totalMs có thể = 0 khi chưa biết. */
    void onProgress(long posMs, long totalMs);
  }

  private interface Playback {
    void play();

    void pause();

    void stop();

    boolean playing();

    long posMs();

    long totalMs();
  }

  private static final AudioPlaybackManager INSTANCE = new AudioPlaybackManager();

  private final ScheduledExecutorService ticker =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "audio-ticker");
            t.setDaemon(true);
            return t;
          });
  private String currentId;
  private Playback current;
  private Listener listener;
  private ScheduledFuture<?> tick;

  private AudioPlaybackManager() {}

  public static AudioPlaybackManager get() {
    return INSTANCE;
  }

  /** Cùng id: đang phát → tạm dừng, đang tạm dừng → phát tiếp. Khác id: dừng âm thanh cũ rồi phát tệp mới. */
  public synchronized void toggle(String id, Path file, Listener l) throws ClientMediaException {
    if (id.equals(currentId) && current != null) {
      if (current.playing()) current.pause();
      else current.play();
      l.onState(current.playing());
      return;
    }
    stopAll();
    Playback pb = open(file, () -> onFinished(id));
    currentId = id;
    current = pb;
    listener = l;
    pb.play();
    l.onState(true);
    tick = ticker.scheduleWithFixedDelay(this::tickOnce, 0, 100, TimeUnit.MILLISECONDS);
  }

  private synchronized void tickOnce() {
    if (current != null && listener != null) listener.onProgress(current.posMs(), current.totalMs());
  }

  private synchronized void onFinished(String id) {
    if (!id.equals(currentId)) return;
    Listener l = listener;
    long total = current == null ? 0 : current.totalMs();
    stopAll();
    if (l != null) {
      l.onState(false);
      l.onProgress(0, total);
    }
  }

  /** Dừng và giải phóng phát hiện tại (gọi khi đóng app / đăng xuất). */
  public synchronized void stopAll() {
    if (tick != null) tick.cancel(false);
    tick = null;
    Playback p = current;
    Listener l = listener;
    current = null;
    currentId = null;
    listener = null;
    if (p != null) {
      p.stop();
      if (l != null) l.onState(false);
    }
  }

  private static Playback open(Path file, Runnable onEnd) throws ClientMediaException {
    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
    if (name.endsWith(".wav")) {
      try {
        return new ClipPlayback(file, onEnd);
      } catch (IOException | UnsupportedAudioFileException | javax.sound.sampled.LineUnavailableException | IllegalArgumentException e) {
        // rơi xuống MediaPlayer
      }
    }
    try {
      return new FxPlayback(file, onEnd);
    } catch (RuntimeException e) { // javafx.scene.media.MediaException hoặc toolkit chưa chạy
      throw new ClientMediaException("ERR_MEDIA_004", "Không phát được âm thanh này: " + e.getMessage());
    }
  }

  private static final class ClipPlayback implements Playback {
    private final Clip clip;
    private volatile boolean userStop;

    ClipPlayback(Path f, Runnable onEnd) throws IOException, UnsupportedAudioFileException, javax.sound.sampled.LineUnavailableException {
      clip = AudioSystem.getClip();
      try (AudioInputStream in = AudioSystem.getAudioInputStream(f.toFile())) {
        clip.open(in);
      }
      clip.addLineListener(
          ev -> {
            if (ev.getType() == LineEvent.Type.STOP && !userStop && clip.getFramePosition() >= clip.getFrameLength() - 1) onEnd.run(); // hết bài (khác với pause)
          });
    }

    @Override
    public void play() {
      userStop = false;
      if (clip.getFramePosition() >= clip.getFrameLength()) clip.setFramePosition(0);
      clip.start();
    }

    @Override
    public void pause() {
      userStop = true;
      clip.stop();
    }

    @Override
    public void stop() {
      userStop = true;
      clip.stop();
      clip.close();
    }

    @Override
    public boolean playing() {
      return clip.isRunning();
    }

    @Override
    public long posMs() {
      return clip.getMicrosecondPosition() / 1000;
    }

    @Override
    public long totalMs() {
      return clip.getMicrosecondLength() / 1000;
    }
  }

  private static final class FxPlayback implements Playback {
    private final MediaPlayer mp;
    private volatile long pos;
    private volatile long total;

    FxPlayback(Path f, Runnable onEnd) {
      mp = new MediaPlayer(new Media(f.toUri().toString()));
      mp.currentTimeProperty().addListener((o, a, t) -> pos = (long) t.toMillis());
      mp.setOnReady(() -> total = (long) mp.getTotalDuration().toMillis());
      mp.setOnEndOfMedia(onEnd);
      mp.setOnError(onEnd);
    }

    @Override
    public void play() {
      mp.play();
    }

    @Override
    public void pause() {
      mp.pause();
    }

    @Override
    public void stop() {
      mp.stop();
      mp.dispose(); // bắt buộc giải phóng tài nguyên native
    }

    @Override
    public boolean playing() {
      return mp.getStatus() == MediaPlayer.Status.PLAYING;
    }

    @Override
    public long posMs() {
      return pos;
    }

    @Override
    public long totalMs() {
      return total;
    }
  }
}
