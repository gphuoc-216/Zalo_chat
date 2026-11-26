package com.zalochat.shared;

import static org.junit.jupiter.api.Assertions.*;

import com.zalochat.shared.util.MagicBytesUtil;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class MagicBytesUtilTest {

  private static byte[] b(int... v) {
    byte[] o = new byte[16];
    for (int i = 0; i < v.length; i++) o[i] = (byte) v[i];
    return o;
  }

  private static byte[] ascii(String s) {
    byte[] o = new byte[16];
    byte[] a = s.getBytes(StandardCharsets.ISO_8859_1);
    System.arraycopy(a, 0, o, 0, a.length);
    return o;
  }

  @Test
  void detectsSupportedFormats() {
    assertEquals(MagicBytesUtil.JPEG, MagicBytesUtil.detect(b(0xFF, 0xD8, 0xFF, 0xE0), 16));
    assertEquals(MagicBytesUtil.PNG, MagicBytesUtil.detect(b(0x89, 0x50, 0x4E, 0x47), 16));
    assertEquals(MagicBytesUtil.GIF, MagicBytesUtil.detect(ascii("GIF89a"), 16));
    assertEquals(MagicBytesUtil.WEBP, MagicBytesUtil.detect(ascii("RIFF\0\0\0\0WEBP"), 16));
    assertEquals(MagicBytesUtil.WAV, MagicBytesUtil.detect(ascii("RIFF\0\0\0\0WAVE"), 16));
    assertEquals(MagicBytesUtil.MP4, MagicBytesUtil.detect(ascii("\0\0\0\030ftypmp42"), 16));
    assertEquals(MagicBytesUtil.MP3, MagicBytesUtil.detect(ascii("ID3\004"), 16));
    assertEquals(MagicBytesUtil.MP3, MagicBytesUtil.detect(b(0xFF, 0xFB, 0x90, 0x00), 16)); // frame sync, không ID3
  }

  @Test
  void rejectsDisguisedExecutables() {
    byte[] pe = ascii("MZ");
    assertNull(MagicBytesUtil.detect(pe, 16));
    assertFalse(MagicBytesUtil.matchesType("IMAGE", pe, 16));
    assertFalse(MagicBytesUtil.matchesType("FILE", pe, 16));
    assertTrue(MagicBytesUtil.matchesType("FILE", ascii("%PDF-1.7"), 16));
    assertFalse(MagicBytesUtil.matchesType("VIDEO", b(0xFF, 0xD8, 0xFF), 16)); // JPEG giả làm MP4
  }

  @Test
  void blocksDangerousExtensions() {
    for (String n : new String[] {"a.exe", "B.BAT", "x.sh", "y.cmd", "z.msi", "foo.tar.exe"}) assertTrue(MagicBytesUtil.isBlockedExtension(n), n);
    for (String n : new String[] {"a.png", "readme", "exe", "a.exe.txt"}) assertFalse(MagicBytesUtil.isBlockedExtension(n), n);
  }
}
