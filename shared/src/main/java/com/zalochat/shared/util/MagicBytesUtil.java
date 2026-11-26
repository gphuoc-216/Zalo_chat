package com.zalochat.shared.util;

import java.util.Locale;
import java.util.Set;

/** Kiểm tra Magic Bytes thực tế của tệp media (không tin phần mở rộng / MIME do client khai báo) — docs/API-CONTRACTS §2.2. */
public final class MagicBytesUtil {

  public static final String JPEG = "image/jpeg";
  public static final String PNG = "image/png";
  public static final String GIF = "image/gif";
  public static final String WEBP = "image/webp";
  public static final String MP4 = "video/mp4";
  public static final String WAV = "audio/wav";
  public static final String MP3 = "audio/mpeg";

  /** Số byte đầu tệp đủ để nhận diện mọi định dạng ở trên. */
  public static final int HEAD_BYTES = 16;

  private static final Set<String> BLOCKED_EXT = Set.of(".exe", ".bat", ".sh", ".cmd", ".msi");
  private static final Set<String> IMAGE_MIMES = Set.of(JPEG, PNG, GIF, WEBP);
  private static final Set<String> SOUND_MIMES = Set.of(WAV, MP3);

  private MagicBytesUtil() {}

  /** true nếu tên tệp kết thúc bằng đuôi thực thi nguy hiểm (.exe, .bat, .sh, .cmd, .msi), không phân biệt hoa thường. */
  public static boolean isBlockedExtension(String fileName) {
    if (fileName == null) return false;
    String n = fileName.trim().toLowerCase(Locale.ROOT);
    int dot = n.lastIndexOf('.');
    return dot >= 0 && BLOCKED_EXT.contains(n.substring(dot));
  }

  /** @return MIME theo magic bytes (image/*, video/mp4, audio/wav, audio/mpeg) hoặc null nếu không nhận ra. */
  public static String detect(byte[] h, int len) {
    if (len >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) return JPEG;
    if (len >= 4 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return PNG;
    if (len >= 4 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8') return GIF;
    if (len >= 12 && riff(h) && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') return WEBP;
    if (len >= 12 && riff(h) && h[8] == 'W' && h[9] == 'A' && h[10] == 'V' && h[11] == 'E') return WAV;
    if (len >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') return MP4;
    if (len >= 3 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') return MP3;
    // MP3 không có ID3: frame sync = 11 bit 1 (0xFFE), version/layer không phải giá trị dành riêng
    if (len >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0 && (h[1] & 0x18) != 0x08 && (h[1] & 0x06) != 0x00) return MP3;
    return null;
  }

  /** Tệp thực thi (PE "MZ", ELF, script "#!") — bị chặn cả khi gửi dưới dạng FILE với tên đuôi vô hại. */
  public static boolean looksExecutable(byte[] h, int len) {
    return (len >= 2 && h[0] == 'M' && h[1] == 'Z')
        || (len >= 4 && h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F')
        || (len >= 2 && h[0] == '#' && h[1] == '!');
  }

  /** MIME khách khai báo có hợp lệ cho msgType (IMAGE/VIDEO/SOUND) không; FILE nhận mọi MIME. */
  public static boolean isAllowedMime(String msgType, String mime) {
    if (mime == null) return false;
    return switch (msgType) {
      case "IMAGE" -> IMAGE_MIMES.contains(mime);
      case "VIDEO" -> MP4.equals(mime);
      case "SOUND" -> SOUND_MIMES.contains(mime);
      case "FILE" -> true;
      default -> false;
    };
  }

  /** Nội dung thật (theo magic bytes) có đúng loại msgType không. */
  public static boolean matchesType(String msgType, byte[] head, int len) {
    if ("FILE".equals(msgType)) return !looksExecutable(head, len);
    String detected = detect(head, len);
    return detected != null && isAllowedMime(msgType, detected);
  }

  /** Loại msgType suy từ MIME đã lưu (IMAGE/VIDEO/SOUND, còn lại FILE). */
  public static String msgTypeOfMime(String mime) {
    if (mime == null) return "FILE";
    if (IMAGE_MIMES.contains(mime)) return "IMAGE";
    if (MP4.equals(mime)) return "VIDEO";
    if (SOUND_MIMES.contains(mime)) return "SOUND";
    return "FILE";
  }

  private static boolean riff(byte[] h) {
    return h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F';
  }
}
