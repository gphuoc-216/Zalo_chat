package com.zalochat.client.ui;

import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.effect.DropShadow;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.stage.Modality;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

/**
 * Cửa sổ nổi xem trước màn hình mình đang chia sẻ (kiểu Picture-in-Picture của Google Meet): ~320x210, góc dưới bên phải, luôn nằm trên cùng,
 * kéo thả tự do. Khung hình lấy trực tiếp từ {@code ScreenShareManager.setOnFrame} (không tải ngược từ Server). Có chế độ thu gọn
 * (tránh hiệu ứng gương lồng gương khi đang chia sẻ chính màn hình chứa cửa sổ này). Phải dùng trên FX thread, trừ {@link #offerFrame}.
 */
public final class ScreenShareSelfPreviewStage {

  private static final double IMG_W = 302;
  private static final double IMG_H = 128;
  private static final double MARGIN = 8; // chừa chỗ cho bóng đổ của cửa sổ trong suốt
  private static final double W = 320 + 2 * MARGIN;
  private static final double W_COMPACT = 440 + 2 * MARGIN;
  private static final double H_FULL = 210 + 2 * MARGIN;
  private static final double H_COMPACT = 46 + 2 * MARGIN;

  // [ÔN TẬP] PiP: cửa sổ không viền, nền trong suốt
  private final Stage stage = new Stage(StageStyle.TRANSPARENT);
  private final ImageView view = new ImageView();
  private final StackPane imageBox = new StackPane(view);
  private final Label status = new Label("Đang trình chiếu...");
  private final Label fps = new Label();
  private final Button toggle = new Button();
  private final Button stopBtn = new Button("Dừng chia sẻ");
  private HBox titleBar;
  private HBox controls;
  private Button hideBtn;
  private final AtomicReference<byte[]> pending = new AtomicReference<>();
  private boolean compact;
  private double dragDx;
  private double dragDy;
  private long fpsWindowStart = System.nanoTime();
  private int fpsFrames;

  /** @param onStop gọi (FX thread) khi người dùng bấm "Dừng chia sẻ" — nên chạy đúng luồng SCREEN_SHARE_STOP. */
  public ScreenShareSelfPreviewStage(Runnable onStop) {
    Circle dot = new Circle(5, Color.web("#E03131"));
    status.getStyleClass().add("pip-title");
    fps.getStyleClass().add("pip-fps");
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    Button hide = new Button();
    hideBtn = hide;
    hide.setGraphic(Icons.of(Icons.CLOSE, 12, "#FFFFFF"));
    hide.getStyleClass().add("pip-icon");
    hide.setTooltip(new javafx.scene.control.Tooltip("Ẩn cửa sổ xem trước (vẫn đang chia sẻ)"));
    hide.setOnAction(e -> hide());
    titleBar = new HBox(8, dot, status, sp, fps, hide);
    titleBar.setAlignment(Pos.CENTER_LEFT);
    titleBar.getStyleClass().add("pip-titlebar");
    titleBar.setOnMousePressed(e -> {
      dragDx = stage.getX() - e.getScreenX();
      dragDy = stage.getY() - e.getScreenY();
    });
    titleBar.setOnMouseDragged(e -> {
      stage.setX(e.getScreenX() + dragDx);
      stage.setY(e.getScreenY() + dragDy);
    });

    view.setPreserveRatio(true);
    view.setFitWidth(IMG_W); // kích thước cố định: nếu bind theo khung cha thì ảnh lớn kéo khung cha phình theo
    view.setFitHeight(IMG_H);
    imageBox.setMinSize(IMG_W, IMG_H);
    imageBox.setPrefSize(IMG_W, IMG_H);
    imageBox.setMaxSize(IMG_W, IMG_H);
    Rectangle clip = new Rectangle();
    clip.setArcWidth(10);
    clip.setArcHeight(10);
    clip.widthProperty().bind(imageBox.widthProperty());
    clip.heightProperty().bind(imageBox.heightProperty());
    imageBox.setClip(clip);
    imageBox.getStyleClass().add("pip-image");

    toggle.getStyleClass().addAll("mini", "pip-btn");
    toggle.setOnAction(e -> setCompact(!compact));
    stopBtn.getStyleClass().addAll("mini", "pip-stop");
    stopBtn.setOnAction(e -> onStop.run());
    controls = new HBox(8, toggle, stopBtn);
    controls.setAlignment(Pos.CENTER_RIGHT);

    VBox card = new VBox(6, titleBar, imageBox, controls);
    card.getStyleClass().add("pip-card");
    card.setPadding(new Insets(8));
    StackPane root = new StackPane(card);
    root.setPadding(new Insets(MARGIN));
    root.setStyle("-fx-background-color: transparent;");
    card.setEffect(new DropShadow(10, Color.rgb(0, 0, 0, 0.35)));
    Scene scene = new Scene(root, W, H_FULL);
    scene.setFill(Color.TRANSPARENT);
    scene.getStylesheets().add(ScreenShareSelfPreviewStage.class.getResource("/zalochat.css").toExternalForm());
    stage.setScene(scene);
    // [ÔN TẬP] Không chặn cửa sổ khác; dòng dưới: luôn nổi trên cùng
    stage.initModality(Modality.NONE);
    stage.setAlwaysOnTop(true);
    stage.setResizable(false);
    setCompact(false);
  }

  /** Hiện ở góc dưới bên phải màn hình chính. */
  public void show() {
    Rectangle2D b = Screen.getPrimary().getVisualBounds();
    stage.setX(b.getMaxX() - W - 12);
    stage.setY(b.getMaxY() - stage.getHeight() - 12);
    stage.show();
    stage.setAlwaysOnTop(true);
  }

  /** "Hiện xem trước": mở lại (nếu đã ẩn) ở dạng đầy đủ. */
  public void reveal() {
    if (!stage.isShowing()) show();
    setCompact(false);
    stage.toFront();
  }

  /** Dùng cho test giao diện (chụp ảnh scene mà không hiện cửa sổ thật). */
  Scene scene() {
    return stage.getScene();
  }

  public boolean isShowing() {
    return stage.isShowing();
  }

  public boolean isCompact() {
    return compact;
  }

  public void setCompact(boolean on) {
    compact = on;
    imageBox.setVisible(!on);
    imageBox.setManaged(!on);
    fps.setVisible(!on);
    fps.setManaged(!on);
    status.setText(on ? "Đang chia sẻ màn hình" : "Đang trình chiếu...");
    toggle.setText(on ? "Mở rộng" : "Thu gọn");
    // thu gọn: dồn nút vào chính thanh tiêu đề để chỉ còn 1 hàng nhỏ
    titleBar.getChildren().removeAll(toggle, stopBtn);
    controls.getChildren().removeAll(toggle, stopBtn);
    if (on) titleBar.getChildren().addAll(titleBar.getChildren().indexOf(hideBtn), java.util.List.of(toggle, stopBtn));
    else controls.getChildren().addAll(toggle, stopBtn);
    controls.setVisible(!on);
    controls.setManaged(!on);
    double oldW = stage.getWidth();
    double newW = on ? W_COMPACT : W;
    stage.setWidth(newW);
    stage.setHeight(on ? H_COMPACT : H_FULL);
    if (stage.isShowing() && !Double.isNaN(oldW)) stage.setX(stage.getX() + oldW - newW); // giữ nguyên mép phải
    toggle.setMinWidth(Region.USE_PREF_SIZE);
    stopBtn.setMinWidth(Region.USE_PREF_SIZE);
    if (stage.isShowing()) {
      Rectangle2D b = Screen.getPrimary().getVisualBounds();
      if (stage.getY() + stage.getHeight() > b.getMaxY()) stage.setY(b.getMaxY() - stage.getHeight() - 12);
    }
  }

  /** Luồng bất kỳ: giữ khung mới nhất chờ giải mã, không dồn ứ. */
  public void offerFrame(byte[] jpeg) {
    // [ÔN TẬP] Chỉ giữ khung MỚI NHẤT; chỉ xếp 1 lệnh vẽ lên FX thread
    if (pending.getAndSet(jpeg) == null) Platform.runLater(this::decodeLatest);
  }

  private void decodeLatest() {
    // [ÔN TẬP] Lấy khung mới nhất ra vẽ
    byte[] f = pending.getAndSet(null);
    // [ÔN TẬP] Đang thu gọn -> không giải mã ảnh (nhẹ máy)
    if (f == null || compact) { // đang thu gọn: bỏ qua giải mã để nhẹ máy
      fpsFrames++;
      return;
    }
    // [ÔN TẬP] Giải mã JPEG thành ảnh
    Image img = new Image(new ByteArrayInputStream(f));
    if (!img.isError()) view.setImage(img);
    fpsFrames++;
    long now = System.nanoTime();
    if (now - fpsWindowStart >= 1_000_000_000L) {
      // [ÔN TẬP] Hiện số FPS thực tế
      fps.setText(Math.round(fpsFrames * 1e9 / (now - fpsWindowStart)) + " FPS");
      fpsFrames = 0;
      fpsWindowStart = now;
    }
  }

  /** Ẩn cửa sổ nhưng vẫn đang chia sẻ. */
  public void hide() {
    stage.hide();
  }

  /** Đóng hẳn (idempotent). */
  public void close() {
    stage.hide();
    pending.set(null);
    view.setImage(null);
  }
}
