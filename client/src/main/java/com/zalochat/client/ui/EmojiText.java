package com.zalochat.client.ui;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Xử lý văn bản emoji thuần (không dùng JavaFX nên test được không cần màn hình): đổi shortcode → Unicode, nhận diện tin chỉ-emoji. */
public final class EmojiText {

  private static final Map<String, String> SHORTCODES = new LinkedHashMap<>();
  private static final Pattern TOKEN = Pattern.compile("\\S+");

  static {
    SHORTCODES.put(":)", "🙂");
    SHORTCODES.put(":-)", "🙂");
    SHORTCODES.put(":(", "🙁");
    SHORTCODES.put(":D", "😃");
    SHORTCODES.put(":P", "😛");
    SHORTCODES.put(";)", "😉");
    SHORTCODES.put("<3", "❤️");
    SHORTCODES.put(":smile:", "😄");
    SHORTCODES.put(":laugh:", "😂");
    SHORTCODES.put(":cry:", "😢");
    SHORTCODES.put(":angry:", "😡");
    SHORTCODES.put(":wow:", "😮");
    SHORTCODES.put(":heart:", "❤️");
    SHORTCODES.put(":thumbsup:", "👍");
    SHORTCODES.put(":fire:", "🔥");
    SHORTCODES.put(":ok:", "👌");
  }

  private EmojiText() {}

  /** Thay từng "từ" khớp đúng shortcode bằng Unicode; phần còn lại giữ nguyên. */
  public static String convertShortcodes(String text) {
    return TOKEN.matcher(text).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(SHORTCODES.getOrDefault(m.group(), m.group())));
  }

  /** Tin chỉ gồm 1-3 emoji (không chữ khác) → hiển thị phóng to. */
  public static boolean isEmojiOnly(String text) {
    int count = 0;
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      i += Character.charCount(cp);
      if (Character.isWhitespace(cp) || cp == 0xFE0F || cp == 0x200D || (cp >= 0x1F3FB && cp <= 0x1F3FF)) continue; // khoảng trắng, selector, ZWJ, màu da
      if (!isEmojiBase(cp)) return false;
      count++;
    }
    return count >= 1 && count <= 3;
  }

  private static boolean isEmojiBase(int cp) {
    return (cp >= 0x1F300 && cp <= 0x1FAFF) || (cp >= 0x2600 && cp <= 0x27BF) || (cp >= 0x2B00 && cp <= 0x2BFF)
        || (cp >= 0x1F000 && cp <= 0x1F2FF) || cp == 0x2764 || cp == 0x203C || cp == 0x2049 || cp == 0x00A9 || cp == 0x00AE;
  }
}
