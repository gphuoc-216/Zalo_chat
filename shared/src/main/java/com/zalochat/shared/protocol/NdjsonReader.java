package com.zalochat.shared.protocol;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Đọc từng dòng NDJSON UTF-8, chặn dòng quá {@link Packet#MAX_FRAME_BYTES} (BufferedReader.readLine không chặn được → nguy cơ OOM). */
public final class NdjsonReader {

  /** Dòng vượt 64 KB đã bị bỏ qua tới '\n'; luồng vẫn dùng tiếp được. */
  public static final class FrameTooLargeException extends IOException {
    FrameTooLargeException() {
      super("Frame exceeds " + Packet.MAX_FRAME_BYTES + " bytes");
    }
  }

  private final InputStream in;

  public NdjsonReader(InputStream raw) {
    this.in = new BufferedInputStream(raw, 8192);
  }

  /** @return dòng (không gồm '\n'), hoặc null khi hết luồng. */
  public String readLine() throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
    boolean tooBig = false;
    for (int b; (b = in.read()) != -1; ) {
      if (b == '\n') {
        if (tooBig) throw new FrameTooLargeException();
        String s = buf.toString(StandardCharsets.UTF_8);
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
      }
      if (!tooBig) {
        if (buf.size() >= Packet.MAX_FRAME_BYTES) tooBig = true;
        else buf.write(b);
      }
    }
    return null; // EOF (dòng dở dang không có '\n' bị bỏ)
  }
}
