package com.zalochat.client.ui;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.FlowPane;

/** Bảng chọn Emoji theo nhóm. Đổi shortcode/nhận diện tin chỉ-emoji nằm ở {@link EmojiText} (không phụ thuộc JavaFX). */
public final class EmojiPickerPane extends TabPane {

  private static final Map<String, String> GROUPS = new LinkedHashMap<>();

  static {
    GROUPS.put("😀", "😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 😉 😍 🥰 😘 😋 😜 🤔 😐 😴 😢 😭 😡 😮 😱 🥳 😎 🙄");
    GROUPS.put("👍", "👍 👎 👌 ✌️ 🤞 👏 🙌 🙏 💪 👋 🤝 ✋ 👀 🙈");
    GROUPS.put("❤️", "❤️ 🧡 💛 💚 💙 💜 🖤 💔 💕 💖 💯 🔥 ✨ 💥");
    GROUPS.put("🍕", "🎉 🎁 🎂 ☕ 🍕 🍔 🍜 🍺 ⚽ 🎵 📷 💻 📱 🚗");
    GROUPS.put("🌞", "🌞 🌙 ⭐ 🌈 🌸 🌹 🐶 🐱 🐼 🦋 🌊 ☔ 🌲 🍀");
  }

  public EmojiPickerPane(Consumer<String> onPick) {
    setTabClosingPolicy(TabClosingPolicy.UNAVAILABLE);
    setPrefSize(330, 210);
    getStyleClass().add("emoji-picker");
    GROUPS.forEach(
        (title, emojis) -> {
          FlowPane grid = new FlowPane(2, 2);
          grid.setPadding(new Insets(6));
          for (String e : emojis.split(" ")) {
            Button b = new Button(e);
            b.getStyleClass().add("emoji-btn");
            b.setOnAction(ev -> onPick.accept(e));
            grid.getChildren().add(b);
          }
          Tab t = new Tab(title, grid);
          getTabs().add(t);
        });
  }
}
