package com.zalochat.client.ui;

import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * Cửa sổ xem màn hình được chia sẻ: thanh "&lt;Tên&gt; đang chia sẻ màn hình" + Thu nhỏ / Đóng, ảnh JPEG co giãn theo cửa sổ.
 * {@link #offerFrame} gọi được từ luồng nền; chỉ giữ khung mới nhất chờ giải mã nên không bao giờ dồn ứ hình cũ.
 */
public final class ScreenShareViewerPane {

  private final Stage stage = new Stage();
  private final ImageView view = new ImageView();
  private final AtomicReference<byte[]> pending = new AtomicReference<>();

  /** @param onClosed gọi (FX thread) khi người xem đóng cửa sổ — để ngắt kênh nhận khung hình. */
  public ScreenShareViewerPane(Window owner, String sharerName, Runnable onClosed) {
    Label title = new Label(sharerName + " đang chia sẻ màn hình");
    title.setStyle("-fx-text-fill: white; -fx-font-weight: bold;");
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    Button minimize = new Button("Thu nhỏ");
    minimize.setOnAction(e -> stage.setIconified(true));
    Button close = new Button("Đóng màn hình xem");
    close.setStyle("-fx-background-color: #e03131; -fx-text-fill: white; -fx-font-weight: bold;");
    close.setOnAction(e -> close());
    HBox bar = new HBox(10, title, sp, minimize, close);
    bar.setAlignment(Pos.CENTER_LEFT);
    bar.setPadding(new Insets(8, 12, 8, 12));
    bar.setStyle("-fx-background-color: #0068FF;");

    view.setPreserveRatio(true);
    StackPane center = new StackPane(view);
    center.setStyle("-fx-background-color: #10151c;");
    view.fitWidthProperty().bind(center.widthProperty());
    view.fitHeightProperty().bind(center.heightProperty());
    BorderPane root = new BorderPane(center);
    root.setTop(bar);
    Scene scene = new Scene(root, 960, 560);
    scene.getStylesheets().add(ScreenShareViewerPane.class.getResource("/zalochat.css").toExternalForm());
    stage.setScene(scene);
    stage.setTitle("Màn hình của " + sharerName);
    stage.setOnHidden(e -> onClosed.run());
  }

  public void show() {
    stage.show();
    stage.toFront();
  }

  /** Luồng bất kỳ. Khung cũ chưa kịp giải mã bị thay bằng khung mới. */
  public void offerFrame(byte[] jpeg) {
    if (pending.getAndSet(jpeg) == null) Platform.runLater(this::decodeLatest);
  }

  private void decodeLatest() {
    byte[] f = pending.getAndSet(null);
    if (f == null) return;
    Image img = new Image(new ByteArrayInputStream(f));
    if (!img.isError()) view.setImage(img);
  }

  /** Idempotent. */
  public void close() {
    stage.hide();
  }
}
