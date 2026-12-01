package com.zalochat.client.ui;

import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javafx.application.Platform;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;

/**
 * Cửa sổ Video Call in-app chuẩn Zalo PC: nền tối, màn hình video đối phương ở trung tâm, cửa sổ PiP xem trước camera của mình
 * góc trên phải, và thanh điều khiển nổi (Tắt/Bật Micro, Tắt/Bật Camera, Kết thúc). Chạy hoàn toàn trong tiến trình JavaFX.
 */
public final class VideoCallDialog implements CallDialog {

  private static final String[] PALETTE = {"#F44336", "#E91E63", "#9C27B0", "#3F51B5", "#009688", "#FF9800", "#795548", "#607D8B"};

  private final Stage stage = new Stage();
  private final Label statusLabel = new Label();
  private final Label liveBadge = new Label("LIVE • HD");
  private final HBox controlsBar = new HBox(14);
  private final VBox pendingOverlay = new VBox(12);
  private final Canvas remoteCanvas = new Canvas(860, 560);
  private final Canvas localCanvas = new Canvas(160, 120);
  private final Label localCamOffLabel = new Label("Camera đã tắt");
  private final StackPane pipBox = new StackPane();
  // Hình camera THẬT (JPEG từ CameraCapture / UDP) đè lên khung vẽ; chưa có hình thì khung vẽ avatar hiện ra
  private final ImageView remoteView = new ImageView();
  private final ImageView localView = new ImageView();
  private final AtomicReference<byte[]> pendingRemote = new AtomicReference<>();
  private final AtomicReference<byte[]> pendingLocal = new AtomicReference<>();
  private volatile long lastRemoteNanos;
  private Consumer<Boolean> onCamera = off -> { };

  private final String peerName;
  private final long peerKey;
  private final String myName;
  private final long myKey;
  private final VoiceCallDialog.Actions actions;

  private Timeline clock;
  private Timeline videoLoop;
  private long startNanos;
  private long frameTick;
  private boolean incomingPending;
  private boolean connected;
  private boolean muted;
  private boolean cameraOff;

  public VideoCallDialog(
      Window owner, String peerName, long peerKey, String myName, long myKey, boolean incoming, VoiceCallDialog.Actions actions) {
    this.peerName = peerName == null || peerName.isBlank() ? "Người dùng" : peerName;
    this.peerKey = peerKey;
    this.myName = myName == null || myName.isBlank() ? "Bạn" : myName;
    this.myKey = myKey;
    this.actions = actions;
    this.incomingPending = incoming;

    remoteView.setPreserveRatio(true);
    StackPane remoteLayer = new StackPane(remoteCanvas, remoteView);
    remoteView.fitWidthProperty().bind(remoteLayer.widthProperty());
    remoteView.fitHeightProperty().bind(remoteLayer.heightProperty());
    remoteLayer.setMinSize(320, 240);
    remoteCanvas.widthProperty().bind(remoteLayer.widthProperty());
    remoteCanvas.heightProperty().bind(remoteLayer.heightProperty());
    remoteCanvas.widthProperty().addListener((o, a, b) -> drawFrames());
    remoteCanvas.heightProperty().addListener((o, a, b) -> drawFrames());

    // Header nổi góc trên trái: Tên đối phương + trạng thái/đồng hồ + huy hiệu LIVE
    Label nameLabel = new Label(this.peerName);
    nameLabel.setStyle("-fx-text-fill: white; -fx-font-size: 16px; -fx-font-weight: bold;");
    statusLabel.getStyleClass().add("video-status-pill");
    liveBadge.getStyleClass().add("video-badge-live");
    liveBadge.setVisible(false);
    liveBadge.managedProperty().bind(liveBadge.visibleProperty());
    HBox topLeft = new HBox(10, nameLabel, statusLabel, liveBadge);
    topLeft.setAlignment(Pos.CENTER_LEFT);
    topLeft.setPadding(new Insets(16, 0, 0, 18));

    // Cửa sổ PiP góc trên phải (160x120 bo góc 12px) hiển thị camera của chính mình
    localCamOffLabel.setStyle("-fx-text-fill: #B0B3B8; -fx-font-size: 11px; -fx-font-weight: bold;");
    localCamOffLabel.setVisible(false);
    Label pipSelfTag = new Label("Bạn");
    pipSelfTag.setStyle("-fx-background-color: rgba(0,0,0,0.55); -fx-text-fill: white; -fx-font-size: 10px; -fx-background-radius: 999; -fx-padding: 1 7;");
    StackPane.setAlignment(pipSelfTag, Pos.BOTTOM_LEFT);
    StackPane.setMargin(pipSelfTag, new Insets(0, 0, 6, 8));

    localView.setFitWidth(160);
    localView.setFitHeight(120);
    localView.setPreserveRatio(false);
    pipBox.getChildren().addAll(localCanvas, localView, localCamOffLabel, pipSelfTag);
    pipBox.getStyleClass().add("video-pip");
    pipBox.setMinSize(160, 120);
    pipBox.setPrefSize(160, 120);
    pipBox.setMaxSize(160, 120);
    Rectangle pipClip = new Rectangle(160, 120);
    pipClip.setArcWidth(24);
    pipClip.setArcHeight(24);
    pipBox.setClip(pipClip);

    Region topSpacer = new Region();
    HBox.setHgrow(topSpacer, Priority.ALWAYS);
    HBox topOverlay = new HBox(12, topLeft, topSpacer, pipBox);
    topOverlay.setAlignment(Pos.TOP_LEFT);
    topOverlay.setPadding(new Insets(14, 16, 0, 0));
    topOverlay.setPickOnBounds(false);

    // Overlay giữa màn hình khi đang chờ / đổ chuông / cuộc gọi đến
    Label centerPeerName = new Label(this.peerName);
    centerPeerName.setStyle("-fx-text-fill: white; -fx-font-size: 22px; -fx-font-weight: bold;");
    Label centerSub = new Label(incoming ? "đang gọi video cho bạn..." : "Đang kết nối video...");
    centerSub.setStyle("-fx-text-fill: #B0B3B8; -fx-font-size: 14px;");
    pendingOverlay.getChildren().setAll(Avatars.create(this.peerName, peerKey, 96), centerPeerName, centerSub);
    pendingOverlay.setAlignment(Pos.CENTER);
    pendingOverlay.setPickOnBounds(false);

    // Thanh điều khiển nổi phía dưới
    controlsBar.setAlignment(Pos.CENTER);
    controlsBar.getStyleClass().add("video-controls-bar");
    controlsBar.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

    StackPane root = new StackPane(remoteLayer, pendingOverlay, topOverlay, controlsBar);
    root.getStyleClass().add("video-call-root");
    StackPane.setAlignment(topOverlay, Pos.TOP_CENTER);
    StackPane.setAlignment(controlsBar, Pos.BOTTOM_CENTER);
    StackPane.setMargin(controlsBar, new Insets(0, 0, 22, 0));

    Scene scene = new Scene(root, 860, 560);
    scene.getStylesheets().add(VideoCallDialog.class.getResource("/zalochat.css").toExternalForm());
    stage.setScene(scene);
    stage.setTitle(incoming ? "Cuộc gọi video đến" : "Video Call — " + this.peerName);
    stage.setMinWidth(640);
    stage.setMinHeight(420);
    if (owner != null) stage.initOwner(owner);
    stage.setOnCloseRequest(e -> {
      e.consume();
      if (this.incomingPending) actions.reject().run();
      else actions.hangup().run();
    });

    if (incoming) {
      statusLabel.setText("Cuộc gọi video đến");
      Button rejectBtn = pillButton("Từ chối", "video-reject-btn", () -> actions.reject().run());
      Button acceptBtn = pillButton("Nghe máy (Video)", "video-accept-btn", () -> actions.accept().run());
      acceptBtn.setGraphic(Icons.of(Icons.VIDEO, 16, "#FFFFFF"));
      controlsBar.getChildren().setAll(rejectBtn, acceptBtn);
    } else {
      statusLabel.setText("Đang kết nối...");
      showInCallButtons();
    }

    startVideoLoop();
    drawFrames();
  }

  @Override
  public void show() {
    stage.show();
    stage.toFront();
  }

  @Override
  public void setStatus(String text) {
    statusLabel.setText(text);
  }

  @Override
  public void setRinging() {
    statusLabel.setText("Đang đổ chuông...");
    if (pendingOverlay.getChildren().size() >= 3 && pendingOverlay.getChildren().get(2) instanceof Label l) {
      l.setText("Đang đổ chuông...");
    }
  }

  @Override
  public void showInCallButtons() {
    incomingPending = false;
    Button micBtn = roundCtrlButton(Icons.MIC, "Tắt micro");
    micBtn.setOnAction(e -> {
      muted = !muted;
      micBtn.setGraphic(Icons.of(muted ? Icons.MIC_OFF : Icons.MIC, 20, muted ? "#18191A" : "#FFFFFF"));
      micBtn.setTooltip(new Tooltip(muted ? "Bật micro" : "Tắt micro"));
      setOffStyle(micBtn, muted);
      actions.mute().accept(muted);
    });

    Button camBtn = roundCtrlButton(Icons.VIDEO, "Tắt camera");
    camBtn.setOnAction(e -> {
      cameraOff = !cameraOff;
      camBtn.setGraphic(Icons.of(cameraOff ? Icons.VIDEO_OFF : Icons.VIDEO, 20, cameraOff ? "#18191A" : "#FFFFFF"));
      camBtn.setTooltip(new Tooltip(cameraOff ? "Bật camera" : "Tắt camera"));
      setOffStyle(camBtn, cameraOff);
      localCamOffLabel.setVisible(cameraOff);
      if (cameraOff) localView.setImage(null);
      onCamera.accept(cameraOff);
      drawFrames();
    });

    Button hangupBtn = new Button();
    hangupBtn.setGraphic(Icons.of(Icons.CALL_END, 22, "#FFFFFF"));
    hangupBtn.getStyleClass().add("video-hangup-btn");
    hangupBtn.setTooltip(new Tooltip("Kết thúc cuộc gọi"));
    hangupBtn.setFocusTraversable(false);
    hangupBtn.setOnAction(e -> actions.hangup().run());

    controlsBar.getChildren().setAll(micBtn, camBtn, hangupBtn);
  }

  @Override
  public void setConnected() {
    connected = true;
    pendingOverlay.setVisible(false);
    liveBadge.setVisible(true);
    showInCallButtons();
    startNanos = System.nanoTime();
    statusLabel.setText("00:00");
    if (clock != null) clock.stop();
    clock = new Timeline(new KeyFrame(Duration.millis(250), e -> statusLabel.setText(MediaBubbles.mmss((System.nanoTime() - startNanos) / 1_000_000))));
    clock.setCycleCount(Timeline.INDEFINITE);
    clock.play();
    drawFrames();
  }

  @Override
  public void close() {
    if (clock != null) {
      clock.stop();
      clock = null;
    }
    if (videoLoop != null) {
      videoLoop.stop();
      videoLoop = null;
    }
    stage.hide();
  }

  /** Nút Tắt/Bật camera: true = tắt (CallController dừng gửi khung). */
  public void setOnCamera(Consumer<Boolean> onCamera) {
    this.onCamera = onCamera;
  }

  /** Khung camera của đối phương (luồng bất kỳ). Chỉ giữ khung mới nhất chờ vẽ. */
  public void offerRemoteFrame(byte[] jpeg) {
    lastRemoteNanos = System.nanoTime();
    if (pendingRemote.getAndSet(jpeg) == null) Platform.runLater(() -> decode(pendingRemote, remoteView));
  }

  /** Khung camera của chính mình cho ô PiP (luồng bất kỳ). */
  public void offerLocalFrame(byte[] jpeg) {
    if (pendingLocal.getAndSet(jpeg) == null) Platform.runLater(() -> {
      if (!cameraOff) decode(pendingLocal, localView);
      else pendingLocal.set(null);
    });
  }

  private static void decode(AtomicReference<byte[]> pending, ImageView view) {
    byte[] f = pending.getAndSet(null);
    if (f == null) return;
    Image img = new Image(new ByteArrayInputStream(f));
    if (!img.isError()) view.setImage(img);
  }

  /** Cho phép test kiểm tra trạng thái camera đã bật/tắt. */
  public boolean isCameraOff() {
    return cameraOff;
  }

  private void startVideoLoop() {
    videoLoop = new Timeline(new KeyFrame(Duration.millis(66), e -> {
      frameTick++;
      if (remoteView.getImage() != null && System.nanoTime() - lastRemoteNanos > 1_500_000_000L) remoteView.setImage(null); // bên kia tắt camera / mất hình
      drawFrames();
    }));
    videoLoop.setCycleCount(Timeline.INDEFINITE);
    videoLoop.play();
  }

  private void drawFrames() {
    drawStream(remoteCanvas, peerName, peerKey, connected, false);
    drawStream(localCanvas, myName, myKey, !cameraOff, true);
  }

  private void drawStream(Canvas canvas, String labelName, long colorKey, boolean activeStream, boolean isLocalPip) {
    double w = canvas.getWidth();
    double h = canvas.getHeight();
    if (w <= 2 || h <= 2) return;
    GraphicsContext g = canvas.getGraphicsContext2D();
    String accentHex = PALETTE[(int) Math.floorMod(colorKey, 8L)];
    Color accent = Color.web(accentHex);

    if (!activeStream) {
      g.setFill(Color.web(isLocalPip ? "#242526" : "#18191A"));
      g.fillRect(0, 0, w, h);
      return;
    }

    double phase = frameTick * 0.08;
    double shift = (Math.sin(phase) + 1.0) * 0.5;
    Color c1 = Color.color(accent.getRed() * 0.22 + 0.06, accent.getGreen() * 0.22 + 0.08, accent.getBlue() * 0.26 + 0.14);
    Color c2 = Color.color(0.08 + shift * 0.04, 0.10 + shift * 0.05, 0.14 + shift * 0.06);
    g.setFill(new LinearGradient(0, 0, 1, 1, true, CycleMethod.NO_CYCLE, new Stop(0, c1), new Stop(1, c2)));
    g.fillRect(0, 0, w, h);

    // Vòng sóng ánh sáng động mô phỏng luồng camera & voice reactive
    double cx = w / 2.0;
    double cy = h / 2.0;
    double baseR = isLocalPip ? 24.0 : Math.min(w, h) * 0.14;
    double pulse = Math.abs(Math.sin(phase * 1.4)) * (isLocalPip ? 8.0 : 22.0);
    g.setStroke(Color.color(accent.getRed(), accent.getGreen(), accent.getBlue(), 0.28));
    g.setLineWidth(isLocalPip ? 2.0 : 3.5);
    g.strokeOval(cx - baseR - pulse, cy - baseR - pulse, (baseR + pulse) * 2, (baseR + pulse) * 2);

    // Vòng tròn đại diện người tham gia trong khung camera
    g.setFill(accent);
    g.fillOval(cx - baseR, cy - baseR, baseR * 2, baseR * 2);
    g.setFill(Color.WHITE);
    int cp = labelName.isBlank() ? '?' : labelName.strip().codePointAt(0);
    String initial = new String(Character.toChars(cp)).toUpperCase();
    g.setFont(Font.font("Segoe UI", FontWeight.BOLD, baseR * 0.85));
    double textOffset = baseR * 0.32;
    g.fillText(initial, cx - textOffset, cy + textOffset);

    if (!isLocalPip) {
      g.setFill(Color.rgb(255, 255, 255, 0.65));
      g.setFont(Font.font("Segoe UI", FontWeight.NORMAL, 12));
      g.fillText("Camera • " + labelName, 20, h - 22);
    }
  }

  private static Button roundCtrlButton(String icon, String tip) {
    Button b = new Button();
    b.setGraphic(Icons.of(icon, 20, "#FFFFFF"));
    b.getStyleClass().add("video-ctrl-btn");
    b.setTooltip(new Tooltip(tip));
    b.setFocusTraversable(false);
    return b;
  }

  private static Button pillButton(String text, String styleClass, Runnable action) {
    Button b = new Button(text);
    b.getStyleClass().add(styleClass);
    b.setFocusTraversable(false);
    b.setOnAction(e -> action.run());
    return b;
  }

  private static void setOffStyle(Button b, boolean off) {
    b.getStyleClass().remove("video-ctrl-off");
    if (off) b.getStyleClass().add("video-ctrl-off");
  }
}
