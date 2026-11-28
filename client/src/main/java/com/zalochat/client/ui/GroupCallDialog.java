package com.zalochat.client.ui;

import java.util.List;
import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;

/**
 * Cửa sổ phòng họp: tên hội thoại, đồng hồ, danh sách người tham gia (avatar), các nút Tắt mic / Chia sẻ màn hình / Xem màn hình / Rời cuộc gọi.
 * Chỉ hiển thị + gọi callback; logic nằm ở {@link GroupCallController}. Phải dùng trên FX thread.
 */
final class GroupCallDialog {

  /** leave: rời phòng (cũng là nút X); mute: true = tắt micro; toggleShare: bật/tắt chia sẻ màn hình; watch: mở màn hình người khác đang chia sẻ. */
  record Actions(Runnable leave, Consumer<Boolean> mute, Runnable toggleShare, Runnable watch) {}

  private final Stage stage = new Stage();
  private final Label status = new Label();
  private final Label clockLabel = new Label("00:00");
  private final FlowPane people = new FlowPane(14, 12);
  private final Button shareBtn;
  private final Timeline clock;
  private final long startNanos = System.nanoTime();
  private boolean muted;

  GroupCallDialog(Window owner, String title, Actions actions) {
    Label name = new Label(title);
    name.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: #1b2733;");
    status.setStyle("-fx-text-fill: #5b6b7c; -fx-font-size: 13px;");
    clockLabel.setStyle("-fx-text-fill: #0068FF; -fx-font-size: 13px; -fx-font-weight: bold;");
    people.setAlignment(Pos.CENTER);
    people.setPadding(new Insets(10, 0, 10, 0));

    Button muteBtn = button("Tắt mic", "#5b6b7c");
    muteBtn.setOnAction(e -> {
      muted = !muted;
      muteBtn.setText(muted ? "Bật mic" : "Tắt mic");
      muteBtn.setStyle(style(muted ? "#f08c00" : "#5b6b7c"));
      actions.mute().accept(muted);
    });
    shareBtn = button("Chia sẻ màn hình", "#0068FF");
    shareBtn.setOnAction(e -> actions.toggleShare().run());
    Button watchBtn = button("Xem màn hình", "#0b7285");
    watchBtn.setOnAction(e -> actions.watch().run());
    Button leaveBtn = button("Rời cuộc gọi", "#e03131");
    leaveBtn.setOnAction(e -> actions.leave().run());
    HBox buttons = new HBox(10, muteBtn, shareBtn, watchBtn, leaveBtn);
    buttons.setAlignment(Pos.CENTER);

    VBox card = new VBox(8, name, clockLabel, status, people, buttons);
    card.setAlignment(Pos.TOP_CENTER);
    card.setPadding(new Insets(20, 22, 20, 22));
    card.setStyle("-fx-background-color: white;");
    Scene scene = new Scene(card, 560, 340);
    scene.getStylesheets().add(GroupCallDialog.class.getResource("/zalochat.css").toExternalForm());
    stage.setScene(scene);
    stage.setTitle("Cuộc gọi nhóm - " + title);
    stage.setAlwaysOnTop(true);
    if (owner != null) stage.initOwner(owner);
    stage.setOnCloseRequest(e -> {
      e.consume(); // đóng cửa sổ = rời phòng, để Server báo những người còn lại
      actions.leave().run();
    });
    clock = new Timeline(new KeyFrame(Duration.seconds(1), e -> {
      long s = (System.nanoTime() - startNanos) / 1_000_000_000L;
      clockLabel.setText(String.format("%02d:%02d", s / 60, s % 60));
    }));
    clock.setCycleCount(Timeline.INDEFINITE);
    clock.play();
  }

  void setStatus(String text) {
    status.setText(text);
  }

  void setParticipants(List<String> names) {
    people.getChildren().clear();
    for (String n : names) {
      Label l = new Label(n);
      l.setStyle("-fx-text-fill: #1b2733; -fx-font-size: 12px;");
      l.setMaxWidth(90);
      VBox box = new VBox(4, Avatars.create(n, n.hashCode(), 56), l);
      box.setAlignment(Pos.CENTER);
      people.getChildren().add(box);
    }
  }

  void setSharing(boolean sharing) {
    shareBtn.setText(sharing ? "Dừng chia sẻ" : "Chia sẻ màn hình");
    shareBtn.setStyle(style(sharing ? "#e03131" : "#0068FF"));
  }

  void show() {
    stage.show();
    stage.toFront();
  }

  void close() {
    clock.stop();
    stage.hide();
  }

  private static Button button(String text, String color) {
    Button b = new Button(text);
    b.setStyle(style(color));
    return b;
  }

  private static String style(String color) {
    return "-fx-background-color: " + color + "; -fx-text-fill: white; -fx-font-weight: bold; -fx-background-radius: 18; -fx-padding: 8 14 8 14;";
  }
}
