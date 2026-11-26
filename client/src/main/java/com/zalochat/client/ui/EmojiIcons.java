package com.zalochat.client.ui;

import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Ellipse;
import javafx.scene.shape.SVGPath;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.transform.Scale;

/**
 * 6 biểu tượng Reaction (👍 ❤️ 😂 😮 😢 😡) vẽ bằng hình vector nhiều màu: JavaFX trên Windows vẽ emoji Unicode đen trắng, còn chuỗi emoji
 * trong gói tin/DB vẫn giữ nguyên. Vẽ trong hệ tọa độ 24x24 rồi co giãn theo {@code size}.
 */
final class EmojiIcons {

  private static final String VARIATION_SELECTOR = new String(Character.toChars(0xFE0F));
  private static final String THUMB = "M1 21h4V9H1v12zm22-11c0-1.1-.9-2-2-2h-6.31l.95-4.57.03-.32c0-.41-.17-.79-.44-1.06L14.17 1 7.59 7.59C7.22 7.95 7 8.45 7 9v10c0 1.1.9 2 2 2h9c.83 0 1.54-.5 1.84-1.22l3.02-7.05c.09-.23.14-.47.14-.73v-2z";
  private static final String HEART = "M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z";
  private static final Color DARK = Color.web("#5A3A1E");
  private static final Color YELLOW_TOP = Color.web("#FFE066");
  private static final Color YELLOW_BOTTOM = Color.web("#FFB300");

  private EmojiIcons() {}

  /** Khóa dùng chung: bỏ U+FE0F để "❤" và "❤️" cùng map về một icon. null nếu không thuộc 6 reaction. */
  static String key(String emoji) {
    if (emoji == null) return null;
    String e = emoji.replace(VARIATION_SELECTOR, "").strip();
    return switch (e) {
      case "👍", "❤", "😂", "😮", "😢", "😡" -> e;
      default -> null;
    };
  }

  /** @return icon màu cỡ size x size, hoặc null nếu {@code emoji} không phải 1 trong 6 reaction. */
  static Node reaction(String emoji, double size) {
    String k = key(emoji);
    if (k == null) return null;
    Group g = new Group();
    switch (k) {
      case "👍" -> g.getChildren().add(path(THUMB, Color.web("#FFB300")));
      case "❤" -> g.getChildren().add(path(HEART, Color.web("#F33E58")));
      case "😂" -> {
        g.getChildren().add(face(YELLOW_TOP, YELLOW_BOTTOM));
        g.getChildren().add(stroke("M6.3 10.2 Q8 8 9.7 10.2", 1.5));
        g.getChildren().add(stroke("M14.3 10.2 Q16 8 17.7 10.2", 1.5));
        g.getChildren().add(path("M6.5 13.2h11c0 3.6-2.4 6-5.5 6s-5.5-2.4-5.5-6z", DARK));
        g.getChildren().add(path("M8.2 13.2h7.6v1.4H8.2z", Color.WHITE));
        g.getChildren().add(path("M3.2 11.4c1.6 1.2 1.9 2.7.8 3.8-1.1-1.1-1.3-2.4-.8-3.8z", Color.web("#38BDF8")));
        g.getChildren().add(path("M20.8 11.4c-1.6 1.2-1.9 2.7-.8 3.8 1.1-1.1 1.3-2.4.8-3.8z", Color.web("#38BDF8")));
      }
      case "😮" -> {
        g.getChildren().add(face(YELLOW_TOP, YELLOW_BOTTOM));
        g.getChildren().add(eye(8.4, 9.8, 1.4));
        g.getChildren().add(eye(15.6, 9.8, 1.4));
        Ellipse mouth = new Ellipse(12, 16.4, 2.4, 3.2);
        mouth.setFill(DARK);
        g.getChildren().add(mouth);
      }
      case "😢" -> {
        g.getChildren().add(face(YELLOW_TOP, YELLOW_BOTTOM));
        g.getChildren().add(eye(8.4, 10, 1.3));
        g.getChildren().add(eye(15.6, 10, 1.3));
        g.getChildren().add(stroke("M8.6 18 Q12 14.6 15.4 18", 1.5));
        g.getChildren().add(path("M17.4 11.4c-1.7 2.3-1.9 4-.4 5.1 1.5-1.1 1.7-2.8.4-5.1z", Color.web("#38BDF8")));
      }
      default -> { // 😡
        g.getChildren().add(face(Color.web("#FF8A65"), Color.web("#E53935")));
        g.getChildren().add(stroke("M5.6 7.2 L10.2 9.4", 1.7));
        g.getChildren().add(stroke("M18.4 7.2 L13.8 9.4", 1.7));
        g.getChildren().add(eye(8.6, 12, 1.3));
        g.getChildren().add(eye(15.4, 12, 1.3));
        g.getChildren().add(stroke("M8.6 18 Q12 14.8 15.4 18", 1.6));
      }
    }
    g.getTransforms().add(new Scale(size / 24.0, size / 24.0, 0, 0));
    Pane box = new Pane(g);
    box.setMinSize(size, size);
    box.setPrefSize(size, size);
    box.setMaxSize(size, size);
    box.setMouseTransparent(true);
    return box;
  }

  private static Node face(Color top, Color bottom) {
    Circle c = new Circle(12, 12, 11);
    c.setFill(new LinearGradient(0, 0, 0, 1, true, CycleMethod.NO_CYCLE, new Stop(0, top), new Stop(1, bottom)));
    return c;
  }

  private static Node eye(double x, double y, double r) {
    Circle c = new Circle(x, y, r);
    c.setFill(DARK);
    return c;
  }

  private static SVGPath path(String d, Color fill) {
    SVGPath p = new SVGPath();
    p.setContent(d);
    p.setFill(fill);
    return p;
  }

  private static SVGPath stroke(String d, double width) {
    SVGPath p = new SVGPath();
    p.setContent(d);
    p.setFill(null);
    p.setStroke(DARK);
    p.setStrokeWidth(width);
    p.setStrokeLineCap(StrokeLineCap.ROUND);
    return p;
  }
}
