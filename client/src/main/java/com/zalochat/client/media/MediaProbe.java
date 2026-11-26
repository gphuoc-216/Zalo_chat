package com.zalochat.client.media;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;

/** Đọc nhanh thời lượng (ms) mà không cần giải mã: MP4 qua hộp moov/mvhd, WAV qua javax.sound. Không xác định được → null. */
public final class MediaProbe {

  private MediaProbe() {}

  public static Integer mp4DurationMs(Path file) {
    try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
      long pos = 0;
      long len = f.length();
      while (pos + 8 <= len) {
        f.seek(pos);
        long size = f.readInt() & 0xFFFFFFFFL;
        int type = f.readInt();
        long header = 8;
        if (size == 1) {
          size = f.readLong();
          header = 16;
        } else if (size == 0) {
          size = len - pos;
        }
        if (size < header) return null;
        if (type == 0x6D6F6F76) { // 'moov': mvhd là hộp con đầu tiên
          long inner = pos + header;
          f.seek(inner);
          long mvSize = f.readInt() & 0xFFFFFFFFL;
          if (f.readInt() != 0x6D766864 || mvSize < 28) return null; // 'mvhd'
          int version = f.readUnsignedByte();
          f.skipBytes(3);
          long timescale;
          long duration;
          if (version == 1) {
            f.skipBytes(16);
            timescale = f.readInt() & 0xFFFFFFFFL;
            duration = f.readLong();
          } else {
            f.skipBytes(8);
            timescale = f.readInt() & 0xFFFFFFFFL;
            duration = f.readInt() & 0xFFFFFFFFL;
          }
          return timescale == 0 ? null : (int) Math.min(Integer.MAX_VALUE, duration * 1000 / timescale);
        }
        pos += size;
      }
    } catch (IOException e) {
      return null;
    }
    return null;
  }

  public static Integer wavDurationMs(Path file) {
    try (AudioInputStream in = AudioSystem.getAudioInputStream(file.toFile())) {
      AudioFormat f = in.getFormat();
      if (in.getFrameLength() < 0 || f.getFrameRate() <= 0) return null;
      return (int) (in.getFrameLength() * 1000 / f.getFrameRate());
    } catch (UnsupportedAudioFileException | IOException e) {
      return null;
    }
  }
}
