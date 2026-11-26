package com.zalochat.client.ui;

import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;

/** Avatar chữ cái đầu; màu cố định theo key % 8 để cùng một người luôn cùng màu. */
final class Avatars {
  private static final String[] COLORS = {"#F44336", "#E91E63", "#9C27B0", "#3F51B5", "#009688", "#FF9800", "#795548", "#607D8B"};

  private Avatars() {}

  /** Avatar kèm chấm trạng thái (xanh = online, xám = offline) ở góc dưới phải. */
  static Node withPresence(String name, long colorKey, double size, boolean online) {
    if (!online) return create(name, colorKey, size); // chỉ hiện chấm xanh khi đang Online (giống Zalo)
    javafx.scene.shape.Circle dot = new javafx.scene.shape.Circle(size * 0.14, javafx.scene.paint.Color.web("#31c24d"));
    dot.setStroke(javafx.scene.paint.Color.WHITE);
    dot.setStrokeWidth(2);
    StackPane p = new StackPane(create(name, colorKey, size), dot);
    StackPane.setAlignment(dot, Pos.BOTTOM_RIGHT);
    p.setMaxSize(size, size);
    return p;
  }

  static Node create(String name, long colorKey, double size) {
    int cp = name == null || name.isBlank() ? '?' : name.strip().codePointAt(0);
    Label l = new Label(new String(Character.toChars(cp)).toUpperCase());
    l.setStyle("-fx-text-fill: white; -fx-font-weight: bold; -fx-font-size: " + (int) (size * 0.45) + "px;");
    StackPane p = new StackPane(l);
    p.setAlignment(Pos.CENTER);
    p.setMinSize(size, size);
    p.setPrefSize(size, size);
    p.setMaxSize(size, size);
    p.setStyle("-fx-background-radius: 999; -fx-background-color: " + COLORS[(int) Math.floorMod(colorKey, 8L)] + ";");
    return p;
  }
}
