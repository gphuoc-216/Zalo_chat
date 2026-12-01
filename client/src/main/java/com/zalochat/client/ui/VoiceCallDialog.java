package com.zalochat.client.ui;

import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;

/**
 * Cửa sổ cuộc gọi thoại: cuộc gọi đến (Nghe máy xanh / Từ chối đỏ), đang gọi ("Đang đổ chuông..."), đang nói (đồng hồ 00:00,
 * Tắt/Bật Micro, Kết thúc). Chỉ hiển thị + gọi callback; logic mạng nằm ở {@link CallController}. Phải dùng trên FX thread.
 */
public final class VoiceCallDialog implements CallDialog {

  /** accept/reject: cuộc gọi đến; hangup: đang gọi hoặc đang nói (cũng là nút X của cửa sổ); mute: true = tắt micro. */
  public record Actions(Runnable accept, Runnable reject, Runnable hangup, Consumer<Boolean> mute) {}

  private final Stage stage = new Stage();
  private final Label status = new Label();
  private final HBox buttons = new HBox(14);
  private final Actions actions;
  private Timeline clock;
  private long startNanos;
  private boolean incomingPending;
  private boolean muted;

  public VoiceCallDialog(Window owner, String peerName, long colorKey, boolean incoming, Actions actions) {
    this.actions = actions;
    this.incomingPending = incoming;
    Label name = new Label(peerName);
    name.setStyle("-fx-font-size: 20px; -fx-font-weight: bold; -fx-text-fill: #1b2733;");
    status.setStyle("-fx-text-fill: #5b6b7c; -fx-font-size: 14px;");
    buttons.setAlignment(Pos.CENTER);
    VBox card = new VBox(10, Avatars.create(peerName, colorKey, 84), name, status, buttons);
    card.setAlignment(Pos.CENTER);
    card.setPadding(new Insets(26, 34, 24, 34));
    card.setStyle("-fx-background-color: white;");
    Scene scene = new Scene(card, 320, 330);
    scene.getStylesheets().add(VoiceCallDialog.class.getResource("/zalochat.css").toExternalForm());
    stage.setScene(scene);
    stage.setTitle(incoming ? "Cuộc gọi đến" : "Cuộc gọi thoại");
    stage.setResizable(false);
    stage.setAlwaysOnTop(true);
    if (owner != null) stage.initOwner(owner);
    stage.setOnCloseRequest(e -> {
      e.consume(); // đóng cửa sổ = từ chối / cúp máy, để server và đối phương được báo
      if (this.incomingPending) actions.reject().run();
      else actions.hangup().run();
    });
    if (incoming) {
      status.setText("đang gọi cho bạn...");
      buttons.getChildren().addAll(button("Từ chối", "#e03131", () -> actions.reject().run()), button("Nghe máy", "#31c24d", () -> actions.accept().run()));
    } else {
      status.setText("Đang kết nối...");
      showInCallButtons();
    }
  }

  public void show() {
    stage.show();
    stage.toFront();
  }

  public void setStatus(String text) {
    status.setText(text);
  }

  public void setRinging() {
    status.setText("Đang đổ chuông...");
  }

  /** Chuyển sang giao diện đang nói (dùng khi vừa nghe máy hoặc khi đối phương nghe máy). */
  public void showInCallButtons() {
    incomingPending = false;
    Button mic = button("Tắt micro", "#6b7a8a", null);
    mic.setGraphic(Icons.of(Icons.MIC, 16, "#FFFFFF"));
    mic.setOnAction(e -> {
      muted = !muted;
      mic.setText(muted ? "Bật micro" : "Tắt micro");
      mic.setGraphic(Icons.of(muted ? Icons.MIC_OFF : Icons.MIC, 16, "#FFFFFF"));
      actions.mute().accept(muted);
    });
    buttons.getChildren().setAll(mic, button("Kết thúc", "#e03131", () -> actions.hangup().run()));
  }

  /** Bắt đầu đồng hồ 00:00. */
  public void setConnected() {
    showInCallButtons();
    startNanos = System.nanoTime();
    status.setText("00:00");
    clock = new Timeline(new KeyFrame(Duration.millis(250), e -> status.setText(MediaBubbles.mmss((System.nanoTime() - startNanos) / 1_000_000))));
    clock.setCycleCount(Timeline.INDEFINITE);
    clock.play();
  }

  /** Idempotent. */
  public void close() {
    if (clock != null) clock.stop();
    stage.hide();
  }

  private static Button button(String text, String color, Runnable action) {
    Button b = new Button(text);
    b.setStyle("-fx-background-color: " + color + "; -fx-text-fill: white; -fx-font-weight: bold; -fx-background-radius: 20; -fx-padding: 9 18; -fx-cursor: hand;");
    if (action != null) b.setOnAction(e -> action.run());
    return b;
  }
}
