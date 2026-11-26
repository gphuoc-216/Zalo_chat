package com.zalochat.client;

import static org.junit.jupiter.api.Assertions.*;

import com.zalochat.client.ui.EmojiText;
import org.junit.jupiter.api.Test;

class EmojiTextTest {
  @Test
  void emojiHelpers() {
    assertEquals("😄 hello ❤️", EmojiText.convertShortcodes(":smile: hello <3"));
    assertTrue(EmojiText.isEmojiOnly("😂🔥"));
    assertFalse(EmojiText.isEmojiOnly("😂🔥😂🔥"));
    assertFalse(EmojiText.isEmojiOnly("hi 😂"));
  }
}
