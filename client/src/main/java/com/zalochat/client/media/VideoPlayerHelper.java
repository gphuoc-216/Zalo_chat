package com.zalochat.client.media;

import java.awt.Desktop;
import java.nio.file.Path;
import com.zalochat.client.ui.Icons;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Cửa sổ phát video JavaFX (Play/Pause, thanh tua, âm lượng). Đóng cửa sổ → stop() + dispose(). Codec không hỗ trợ → nút mở bằng trình phát của hệ điều hành. */
public final class VideoPlayerHelper {

  private static final Logger log = LoggerFactory.getLogger(VideoPlayerHelper.class);

  private VideoPlayerHelper() {}

  /** Gọi trên FX thread; {@code file} là tệp .mp4 đã tải đầy đủ vào cache. */
  public static void open(Window owner, Path file, String title) {
    Stage stage = new Stage();
    stage.initOwner(owner);
    stage.setTitle(title);
    BorderPane root = new BorderPane();
    root.setStyle("-fx-background-color: black;");
    Scene scene = new Scene(root, 800, 520);
    stage.setScene(scene);

    MediaPlayer mp;
    try {
      mp = new MediaPlayer(new Media(file.toUri().toString()));
    } catch (RuntimeException e) { // javafx.scene.media.MediaException: định dạng/codec không hỗ trợ
      log.info("Không mở được video trong app: {}", e.toString());
      root.setCenter(fallback(file, "Không phát được video này trong ứng dụng."));
      stage.show();
      return;
    }
    final MediaPlayer player = mp;
    MediaView view = new MediaView(player);
    view.setPreserveRatio(true);
    StackPane stage0 = new StackPane(view);
    view.fitWidthProperty().bind(stage0.widthProperty());
    view.fitHeightProperty().bind(stage0.heightProperty());
    root.setCenter(stage0);

    Button play = new Button();
    play.setGraphic(Icons.of(Icons.PAUSE, 20, "#FFFFFF"));
    play.getStyleClass().add("icon-btn");
    play.setOnAction(e -> {
      if (player.getStatus() == MediaPlayer.Status.PLAYING) player.pause();
      else player.play();
    });
    player.statusProperty().addListener((o, a, s) -> play.setGraphic(Icons.of(s == MediaPlayer.Status.PLAYING ? Icons.PAUSE : Icons.PLAY, 20, "#FFFFFF")));
    Slider seek = new Slider(0, 1, 0);
    HBox.setHgrow(seek, Priority.ALWAYS);
    Label time = new Label("0:00 / 0:00");
    time.setStyle("-fx-text-fill: white;");
    Slider vol = new Slider(0, 1, 0.8);
    vol.setPrefWidth(90);
    player.volumeProperty().bind(vol.valueProperty());
    player.setOnReady(() -> seek.setMax(Math.max(1, player.getTotalDuration().toSeconds())));
    player.currentTimeProperty().addListener((o, a, t) -> {
      if (!seek.isValueChanging()) seek.setValue(t.toSeconds());
      time.setText(fmt(t) + " / " + fmt(player.getTotalDuration()));
    });
    seek.valueChangingProperty().addListener((o, a, changing) -> {
      if (!changing) player.seek(Duration.seconds(seek.getValue()));
    });
    seek.setOnMouseReleased(e -> player.seek(Duration.seconds(seek.getValue())));
    player.setOnEndOfMedia(() -> {
      player.pause();
      player.seek(Duration.ZERO);
    });
    player.setOnError(() -> {
      log.info("MediaPlayer lỗi: {}", player.getError());
      Platform.runLater(() -> root.setCenter(fallback(file, "Không phát được video này trong ứng dụng.")));
    });

    HBox controls = new HBox(10, play, seek, time, Icons.of(Icons.VOLUME, 18, "#FFFFFF"), vol);
    controls.setAlignment(Pos.CENTER);
    controls.setPadding(new Insets(8, 12, 8, 12));
    controls.setStyle("-fx-background-color: #1b2733;");
    root.setBottom(controls);

    stage.setOnHidden(e -> {
      player.stop(); // bắt buộc giải phóng tài nguyên native
      player.dispose();
    });
    stage.show();
    player.play();
  }

  private static VBox fallback(Path file, String why) {
    Label l = new Label(why);
    l.setStyle("-fx-text-fill: white; -fx-font-size: 14px;");
    Button b = new Button("Mở bằng trình phát mặc định của hệ điều hành");
    b.setOnAction(e -> {
      Thread t = new Thread(() -> {
        try {
          Desktop.getDesktop().open(file.toFile()); // blocking I/O → luồng nền
        } catch (Exception ex) {
          log.warn("Không mở được bằng trình phát mặc định: {}", ex.toString());
          Platform.runLater(() -> l.setText("Không mở được tệp: " + ex.getMessage()));
        }
      }, "open-default-player");
      t.setDaemon(true);
      t.start();
    });
    b.setDisable(!Desktop.isDesktopSupported());
    VBox box = new VBox(14, l, b);
    box.setAlignment(Pos.CENTER);
    return box;
  }

  /**
   * Trình phát nhỏ nằm NGAY TRONG bong bóng chat (như Zalo PC): khung video rộng {@code width} px + Phát/Dừng, thanh tua, thời gian,
   * nút phóng to ({@code expand}). Vòng đời {@code player} (dispose) do người gọi quản lý. Gọi trên FX thread.
   */
  public static VBox inline(MediaPlayer player, double width, Runnable expand) {
    MediaView view = new MediaView(player);
    view.setPreserveRatio(true);
    view.setFitWidth(width);
    view.setFitHeight(width * 9 / 16);
    StackPane screen = new StackPane(view);
    screen.setMinSize(width, width * 9 / 16);
    screen.setStyle("-fx-background-color: black; -fx-background-radius: 8;");
    screen.setOnMouseClicked(e -> togglePlay(player)); // bấm vào hình cũng phát/dừng

    Button play = new Button();
    play.getStyleClass().add("icon-btn");
    play.setGraphic(Icons.of(player.getStatus() == MediaPlayer.Status.PLAYING ? Icons.PAUSE : Icons.PLAY, 16, "#FFFFFF"));
    play.setOnAction(e -> togglePlay(player));
    player.statusProperty().addListener((o, a, s) -> play.setGraphic(Icons.of(s == MediaPlayer.Status.PLAYING ? Icons.PAUSE : Icons.PLAY, 16, "#FFFFFF")));
    Slider seek = new Slider(0, Math.max(1, player.getTotalDuration() == null || player.getTotalDuration().isUnknown() ? 1 : player.getTotalDuration().toSeconds()), 0);
    HBox.setHgrow(seek, Priority.ALWAYS);
    Label time = new Label("0:00 / 0:00");
    time.setStyle("-fx-text-fill: white; -fx-font-size: 11px;");
    player.totalDurationProperty().addListener((o, a, d) -> seek.setMax(Math.max(1, d.toSeconds())));
    player.currentTimeProperty().addListener((o, a, t) -> {
      if (!seek.isValueChanging()) seek.setValue(t.toSeconds());
      time.setText(fmt(t) + " / " + fmt(player.getTotalDuration()));
    });
    seek.valueChangingProperty().addListener((o, a, changing) -> {
      if (!changing) player.seek(Duration.seconds(seek.getValue()));
    });
    seek.setOnMouseReleased(e -> player.seek(Duration.seconds(seek.getValue())));
    Button full = new Button();
    full.getStyleClass().add("icon-btn");
    full.setGraphic(Icons.of(Icons.SCREEN, 16, "#FFFFFF"));
    full.setOnAction(e -> expand.run());

    HBox controls = new HBox(6, play, seek, time, full);
    controls.setAlignment(Pos.CENTER_LEFT);
    controls.setPadding(new Insets(4, 6, 4, 6));
    controls.setStyle("-fx-background-color: #1b2733; -fx-background-radius: 0 0 8 8;");
    VBox box = new VBox(screen, controls);
    box.setMaxWidth(width);
    return box;
  }

  private static void togglePlay(MediaPlayer player) {
    if (player.getStatus() == MediaPlayer.Status.PLAYING) player.pause();
    else player.play();
  }

  private static String fmt(Duration d) {
    if (d == null || d.isUnknown() || d.isIndefinite()) return "0:00";
    long s = (long) d.toSeconds();
    return (s / 60) + ":" + String.format("%02d", s % 60);
  }
}
