package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.client.media.AudioPlaybackManager;
import com.zalochat.client.media.ClientMediaException;
import com.zalochat.client.media.MediaCache;
import com.zalochat.client.media.VideoPlayerHelper;
import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.LongProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.beans.property.SimpleLongProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.scene.Scene;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dựng bong bóng FILE / IMAGE / VIDEO / SOUND (F04, F07, F08, F09). Trạng thái tạm (tiến độ tải, đang phát...) giữ trong {@link State}
 * theo attachmentId nên vẫn đúng khi danh sách tin được dựng lại. Mọi I/O mạng/đĩa chạy ở luồng nền, cập nhật UI qua Platform.runLater.
 */
final class MediaBubbles {

  /** Metadata tệp đính kèm (khung "attachment" của hợp đồng) + loại tin. */
  record Item(String id, String type, String name, String mime, long size, String sha, boolean hasThumb, Integer durationMs, Integer w, Integer h) {
    static Item parse(JsonNode att, String msgType) {
      if (att == null || !att.isObject()) return null;
      return new Item(
          att.path("attachmentId").asText(null), msgType, att.path("originalName").asText("tệp"), att.path("mimeType").asText(""),
          att.path("fileSizeBytes").asLong(), att.path("sha256").asText(""), att.path("hasThumbnail").asBoolean(),
          att.hasNonNull("durationMs") ? att.get("durationMs").asInt() : null,
          att.hasNonNull("width") ? att.get("width").asInt() : null,
          att.hasNonNull("height") ? att.get("height").asInt() : null);
    }

    Item withId(String newId, boolean thumb, Integer width, Integer height) {
      return new Item(newId, type, name, mime, size, sha, thumb, durationMs, width != null ? width : w, height != null ? height : h);
    }
  }

  /** Trạng thái giao diện của 1 tệp (upload/download/phát). */
  static final class State {
    final DoubleProperty progress = new SimpleDoubleProperty(0);
    final StringProperty status = new SimpleStringProperty("");
    final BooleanProperty busy = new SimpleBooleanProperty(false);
    final BooleanProperty playing = new SimpleBooleanProperty(false);
    final LongProperty posMs = new SimpleLongProperty(0);
    final LongProperty totalMs = new SimpleLongProperty(0);
    final AtomicBoolean cancel = new AtomicBoolean(false);
    volatile Path saved;
  }

  private static final Logger log = LoggerFactory.getLogger(MediaBubbles.class);
  private static final int THUMB_BOX = 320;

  private final ClientApp app;
  private final Supplier<Window> owner;
  private final MediaCache cache = MediaCache.get();
  private final Map<String, State> states = new HashMap<>();
  private final Map<String, Image> images = new HashMap<>();

  MediaBubbles(ClientApp app, Supplier<Window> owner) {
    this.app = app;
    this.owner = owner;
  }

  State state(String key) {
    return states.computeIfAbsent(key, k -> new State());
  }

  // ------------------------------------------------------------------ public builders

  /** Bong bóng cho tệp đã có trên server. */
  Node build(Item it) {
    return switch (it.type()) {
      case "IMAGE" -> image(it);
      case "VIDEO" -> video(it);
      case "SOUND" -> sound(it);
      default -> file(it);
    };
  }

  /** Thẻ tin đang tải lên (tin tạm): tên, dung lượng, thanh tiến trình %, nút Hủy. */
  Node uploading(Item it, State st, Runnable onCancel) {
    Label name = new Label(it.name());
    name.getStyleClass().add("file-name");
    name.setMaxWidth(220);
    Label sub = new Label();
    sub.getStyleClass().add("file-size");
    sub.textProperty().bind(Bindings.createStringBinding(() -> st.status.get().isEmpty() ? human(it.size()) : st.status.get(), st.status));
    Button cancel = new Button();
    cancel.setGraphic(Icons.of(Icons.CLOSE, 14));
    cancel.getStyleClass().add("icon-btn");
    cancel.setTooltip(new javafx.scene.control.Tooltip("Hủy gửi"));
    cancel.setOnAction(e -> onCancel.run());
    HBox top = new HBox(10, typeBadge(it), new VBox(2, name, sub), spacer(), cancel);
    top.setAlignment(Pos.CENTER_LEFT);
    VBox box = new VBox(8, top, thinBar(st.progress, 250));
    box.getStyleClass().add("media-card");
    return box;
  }

  // --------------------------------------------------------------------------- FILE

  private Node file(Item it) {
    State st = state(it.id());
    Label name = new Label(it.name());
    name.getStyleClass().add("file-name");
    name.setMaxWidth(185);
    Label sub = new Label();
    sub.getStyleClass().add("file-size");
    sub.textProperty().bind(Bindings.createStringBinding(() -> st.status.get().isEmpty() ? human(it.size()) : human(it.size()) + " · " + st.status.get(), st.status));

    Button openBtn = new Button("Mở");
    openBtn.getStyleClass().addAll("mini", "mini-ghost");
    openBtn.setGraphic(Icons.of(Icons.FILE, 13, "#0068FF"));
    openBtn.disableProperty().bind(st.busy);
    openBtn.setOnAction(e -> openFileDirect(it, st));

    Button dl = new Button();
    dl.getStyleClass().addAll("mini", "mini-primary");
    dl.textProperty().bind(Bindings.when(st.busy).then("Hủy").otherwise(Bindings.createStringBinding(() -> st.saved != null ? "Lưu lại" : "Tải xuống", st.status, st.busy)));
    Node dlIcon = Icons.of(Icons.DOWNLOAD, 13, "#FFFFFF");
    Node xIcon = Icons.of(Icons.CLOSE, 13, "#FFFFFF");
    dl.graphicProperty().bind(Bindings.createObjectBinding(() -> st.busy.get() ? xIcon : dlIcon, st.busy));
    dl.setOnAction(e -> {
      if (st.busy.get()) st.cancel.set(true);
      else saveFile(it, st);
    });

    HBox btns = new HBox(6, openBtn, dl);
    btns.setAlignment(Pos.CENTER_RIGHT);
    Node bar = thinBar(st.progress, 280);
    bar.visibleProperty().bind(st.busy);
    bar.managedProperty().bind(st.busy);
    HBox top = new HBox(10, typeBadge(it), new VBox(2, name, sub), spacer(), btns);
    top.setAlignment(Pos.CENTER_LEFT);
    VBox box = new VBox(8, top, bar);
    box.getStyleClass().add("media-card");
    return box;
  }

  private void openFileDirect(Item it, State st) {
    if (st.saved != null && Files.exists(st.saved)) {
      openExternally(st.saved, st);
      return;
    }
    Path cached = cache.docFile(it.id(), safeFileName(it.name()));
    if (Files.isRegularFile(cached)) {
      openExternally(cached, st);
      return;
    }
    runTransfer(st, "Đang mở...", () -> app.media().download(it.id(), false, cached, progress(st), st.cancel), p -> {
      st.status.set("Đã mở");
      openExternally(p, st);
    });
  }

  private void saveFile(Item it, State st) {
    FileChooser fc = new FileChooser();
    fc.setTitle("Lưu tệp");
    fc.setInitialFileName(safeFileName(it.name()));
    java.io.File target = fc.showSaveDialog(owner.get());
    if (target == null) return;
    runTransfer(st, "Đang tải...", () -> {
      Path p = app.media().download(it.id(), false, target.toPath(), progress(st), st.cancel);
      st.saved = p;
      return p;
    }, p -> st.status.set("Đã lưu"));
  }

  // -------------------------------------------------------------------------- IMAGE

  private Node image(Item it) {
    double w = THUMB_BOX / 1.6;
    double h = w;
    if (it.w() != null && it.h() != null && it.w() > 0 && it.h() > 0) { // khung giữ chỗ đúng tỷ lệ width/height (tránh nhảy layout khi thumbnail về)
      double s = Math.min(1.0, (double) THUMB_BOX / Math.max(it.w(), it.h()));
      w = Math.max(40, it.w() * s);
      h = Math.max(40, it.h() * s);
    }
    ImageView iv = new ImageView();
    iv.setFitWidth(w);
    iv.setFitHeight(h);
    iv.setPreserveRatio(true);
    Label ph = new Label();
    ph.setGraphic(Icons.of(Icons.IMAGE, 30, "#9AA8BC"));
    ph.getStyleClass().add("img-placeholder");
    StackPane box = new StackPane(ph, iv);
    box.setPrefSize(w, h);
    box.setMinSize(w, h);
    box.setMaxSize(w, h);
    box.getStyleClass().add("img-box");
    box.setCursor(Cursor.HAND);
    box.setOnMouseClicked(e -> lightbox(it));
    Image cached = images.get(it.id());
    if (cached != null) {
      iv.setImage(cached);
      ph.setVisible(false);
    } else if (it.hasThumb()) {
      cache.thumbnail(it.id(), target -> app.media().download(it.id(), true, target, null, null)).whenComplete((p, err) -> {
        if (err != null) {
          log.debug("thumbnail {}: {}", it.id(), err.toString());
          Platform.runLater(() -> ph.setGraphic(Icons.of(Icons.WARNING, 30, "#E0A030")));
          return;
        }
        Platform.runLater(() -> {
          Image img = images.computeIfAbsent(it.id(), k -> new Image(p.toUri().toString()));
          iv.setImage(img);
          ph.setVisible(false);
        });
      });
    }
    return box;
  }

  /** Lightbox: tải ảnh gốc (0x02) về cache rồi hiển thị; có nút Lưu ảnh. */
  private void lightbox(Item it) {
    Stage st = new Stage();
    st.initOwner(owner.get());
    st.setTitle(it.name());
    ProgressIndicator spin = new ProgressIndicator();
    Label msg = new Label();
    msg.setStyle("-fx-text-fill: white;");
    ImageView iv = new ImageView();
    iv.setPreserveRatio(true);
    ScrollPane sp = new ScrollPane(new StackPane(iv));
    sp.setFitToWidth(true);
    sp.setFitToHeight(true);
    sp.setStyle("-fx-background: black; -fx-background-color: black;");
    StackPane center = new StackPane(sp, new VBox(8, spin, msg));
    ((VBox) center.getChildren().get(1)).setAlignment(Pos.CENTER);
    center.setStyle("-fx-background-color: black;");
    Button save = new Button("Lưu ảnh");
    save.setGraphic(Icons.of(Icons.DOWNLOAD, 14, "#1b2733"));
    save.setDisable(true);
    Button close = new Button("Đóng");
    close.setOnAction(e -> st.close());
    HBox bar = new HBox(10, save, close);
    bar.setAlignment(Pos.CENTER);
    bar.setStyle("-fx-padding: 8; -fx-background-color: #1b2733;");
    BorderPane root = new BorderPane(center);
    root.setBottom(bar);
    Scene scene = new Scene(root, 900, 650);
    iv.fitWidthProperty().bind(scene.widthProperty().subtract(30));
    iv.fitHeightProperty().bind(scene.heightProperty().subtract(70));
    st.setScene(scene);
    st.show();
    Path orig = cache.imageFile(it.id());
    AtomicBoolean closed = new AtomicBoolean(false);
    st.setOnHidden(e -> closed.set(true));
    app.async(() -> {
      if (!Files.isRegularFile(orig)) app.media().download(it.id(), false, orig, null, closed);
      return orig;
    }, p -> {
      spin.setVisible(false);
      Image img = new Image(p.toUri().toString());
      if (img.isError()) msg.setText("Không hiển thị được định dạng này (vẫn có thể lưu ảnh).");
      else iv.setImage(img);
      save.setDisable(false);
      save.setOnAction(e -> {
        FileChooser fc = new FileChooser();
        fc.setInitialFileName(safeFileName(it.name()));
        java.io.File dest = fc.showSaveDialog(st);
        if (dest == null) return;
        app.async(() -> Files.copy(p, dest.toPath(), StandardCopyOption.REPLACE_EXISTING), x -> msg.setText("Đã lưu ảnh"), ex -> msg.setText(ClientApp.describe(ex)));
      });
    }, ex -> {
      spin.setVisible(false);
      if (!closed.get()) msg.setText(errText(ex));
    });
  }

  // -------------------------------------------------------------------------- VIDEO

  // Video đang phát NGAY TRONG bong bóng: chỉ 1 video tại một thời điểm (như Zalo PC).
  private String inlineId;
  private MediaPlayer inlinePlayer;
  private Path inlineFile;
  private Runnable inlineRestore; // đưa bong bóng đang phát về dạng thẻ khi chuyển sang video khác

  /** Dừng + giải phóng video đang phát trong bong bóng (đổi hội thoại, đăng xuất). Idempotent. */
  void stopVideo() {
    MediaPlayer p = inlinePlayer;
    Runnable r = inlineRestore;
    inlinePlayer = null;
    inlineId = null;
    inlineFile = null;
    inlineRestore = null;
    if (p != null) {
      p.stop();
      p.dispose(); // bắt buộc giải phóng tài nguyên native
    }
    if (r != null) r.run();
  }

  private Node video(Item it) {
    VBox box = new VBox();
    if (it.id().equals(inlineId) && inlinePlayer != null) { // danh sách tin vừa vẽ lại: giữ video đang phát
      Runnable restore = () -> videoCard(box, it);
      inlineRestore = restore;
      showPlayer(box, it);
      return box;
    }
    videoCard(box, it);
    return box;
  }

  private void showPlayer(VBox box, Item it) {
    box.getStyleClass().clear(); // bỏ kiểu "thẻ" để khung video sát mép
    box.setCursor(Cursor.DEFAULT);
    box.setSpacing(0);
    box.setPrefSize(Region.USE_COMPUTED_SIZE, Region.USE_COMPUTED_SIZE);
    box.getChildren().setAll(inlinePlayerView(it));
  }

  private Node inlinePlayerView(Item it) {
    MediaPlayer p = inlinePlayer;
    Path f = inlineFile;
    return VideoPlayerHelper.inline(p, 300, () -> {
      p.pause();
      VideoPlayerHelper.open(owner.get(), f, it.name()); // phóng to: cửa sổ phát lớn
    });
  }

  /** Phát video ngay trong bong bóng {@code box}; định dạng không hỗ trợ thì mở cửa sổ phát (có nút mở bằng trình phát hệ điều hành). */
  private void playInline(VBox box, Item it, Path f) {
    stopVideo(); // dừng video khác đang phát (và trả bong bóng đó về dạng thẻ)
    MediaPlayer p;
    try {
      p = new MediaPlayer(new Media(f.toUri().toString()));
    } catch (RuntimeException e) { // MediaException: codec không hỗ trợ
      VideoPlayerHelper.open(owner.get(), f, it.name());
      return;
    }
    inlinePlayer = p;
    inlineId = it.id();
    inlineFile = f;
    inlineRestore = () -> videoCard(box, it);
    p.setOnEndOfMedia(() -> {
      p.pause();
      p.seek(javafx.util.Duration.ZERO);
    });
    p.setOnError(() -> Platform.runLater(() -> {
      if (inlinePlayer != p) return;
      stopVideo();
      VideoPlayerHelper.open(owner.get(), f, it.name());
    }));
    showPlayer(box, it);
    p.play();
  }

  private void videoCard(VBox box, Item it) {
    State st = state(it.id());
    StackPane play = new StackPane(Icons.of(Icons.PLAY, 26, "#FFFFFF"));
    play.getStyleClass().add("video-play");
    play.setMinSize(56, 56);
    play.setMaxSize(56, 56);
    Label title = new Label(it.name());
    title.getStyleClass().add("video-title");
    title.setMaxWidth(260);
    title.setAlignment(Pos.CENTER);
    Label meta = new Label();
    meta.getStyleClass().add("video-meta");
    meta.setMaxWidth(Double.MAX_VALUE);
    meta.setAlignment(Pos.CENTER);
    meta.textProperty().bind(Bindings.createStringBinding(
        () -> (it.durationMs() != null ? mmss(it.durationMs()) + " · " : "") + human(it.size()) + (st.status.get().isEmpty() ? "" : " · " + st.status.get()), st.status));
    Node bar = thinBar(st.progress, 260);
    bar.visibleProperty().bind(st.busy);
    bar.managedProperty().bind(st.busy);
    box.getChildren().setAll(play, title, meta, bar);
    box.setSpacing(8);
    box.setAlignment(Pos.CENTER);
    box.setPrefSize(300, 170);
    box.getStyleClass().setAll("video-card");
    box.setCursor(Cursor.HAND);
    box.setOnMouseClicked(e -> {
      if (!box.getStyleClass().contains("video-card")) return; // đang là trình phát: nút điều khiển tự xử lý
      if (st.busy.get()) {
        st.cancel.set(true);
        return;
      }
      playVideo(box, it, st);
    });
  }

  private void playVideo(VBox box, Item it, State st) {
    Path f = cache.videoFile(it.id());
    if (Files.isRegularFile(f)) {
      playInline(box, it, f);
      return;
    }
    runTransfer(st, "Đang tải...", () -> app.media().download(it.id(), false, f, progress(st), st.cancel), p -> {
      st.status.set("");
      playInline(box, it, p);
    });
  }

  // -------------------------------------------------------------------------- SOUND

  private Node sound(Item it) {
    State st = state(it.id());
    if (st.totalMs.get() == 0 && it.durationMs() != null) st.totalMs.set(it.durationMs());
    Button btn = new Button();
    btn.getStyleClass().add("voice-btn");
    Node playIcon = Icons.of(Icons.PLAY, 16, "#FFFFFF");
    Node pauseIcon = Icons.of(Icons.PAUSE, 16, "#FFFFFF");
    btn.graphicProperty().bind(Bindings.when(st.playing).then(pauseIcon).otherwise(playIcon));
    btn.disableProperty().bind(st.busy);
    btn.setOnAction(e -> playSound(it, st));
    Node bar = thinBar(Bindings.createDoubleBinding(
        () -> st.busy.get() ? st.progress.get() : st.totalMs.get() > 0 ? Math.min(1.0, st.posMs.get() / (double) st.totalMs.get()) : 0, st.posMs, st.totalMs, st.busy, st.progress), 150);
    Label time = new Label();
    time.getStyleClass().add("voice-time");
    time.textProperty().bind(Bindings.createStringBinding(() -> mmss(st.posMs.get()) + " / " + mmss(st.totalMs.get()), st.posMs, st.totalMs));
    HBox box = new HBox(10, btn, bar, time);
    box.setAlignment(Pos.CENTER_LEFT);
    box.getStyleClass().add("voice-bubble");
    return box;
  }

  private void playSound(Item it, State st) {
    Path f = cache.audioFile(it.id(), it.mime().contains("mpeg") || it.name().toLowerCase(Locale.ROOT).endsWith(".mp3") ? ".mp3" : ".wav");
    Runnable play = () -> {
      try {
        AudioPlaybackManager.get().toggle(it.id(), f, new AudioPlaybackManager.Listener() {
          @Override
          public void onState(boolean playing) {
            Platform.runLater(() -> st.playing.set(playing));
          }

          @Override
          public void onProgress(long posMs, long totalMs) {
            Platform.runLater(() -> {
              st.posMs.set(posMs);
              if (totalMs > 0) st.totalMs.set(totalMs);
            });
          }
        });
      } catch (ClientMediaException ex) {
        st.status.set(ex.getMessage());
      }
    };
    if (Files.isRegularFile(f)) {
      play.run();
      return;
    }
    runTransfer(st, "", () -> app.media().download(it.id(), false, f, progress(st), st.cancel), p -> play.run());
  }

  // -------------------------------------------------------------------------- helpers

  private interface Job<T> {
    T run() throws Exception;
  }

  /** Chạy tải ở luồng nền: bật busy + tiến độ, kết quả/ lỗi trả về FX thread. */
  private <T> void runTransfer(State st, String busyText, Job<T> job, java.util.function.Consumer<T> ok) {
    st.cancel.set(false);
    st.progress.set(0);
    st.status.set(busyText);
    st.busy.set(true);
    app.async(job::run, r -> {
      st.busy.set(false);
      ok.accept(r);
    }, ex -> {
      st.busy.set(false);
      st.status.set(errText(ex));
    });
  }

  private static com.zalochat.client.network.TlsBinaryClient.Progress progress(State st) {
    return (done, total) -> Platform.runLater(() -> {
      st.progress.set(total == 0 ? 1 : (double) done / total);
      if (!st.status.get().isEmpty() || st.busy.get()) st.status.set((total == 0 ? 100 : done * 100 / total) + "%");
    });
  }

  static String errText(Throwable ex) {
    if (ex instanceof ClientMediaException m) {
      if (ClientMediaException.CANCELLED.equals(m.code)) return "Đã hủy";
      return m.getMessage();
    }
    return ClientApp.describe(ex);
  }

  private void openExternally(Path f, State st) {
    Thread t = new Thread(() -> {
      try {
        Desktop.getDesktop().open(f.toFile());
      } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
        Platform.runLater(() -> st.status.set("Không mở được tệp"));
      }
    }, "open-file");
    t.setDaemon(true);
    t.start();
  }

  private static Region spacer() {
    Region r = new Region();
    HBox.setHgrow(r, Priority.ALWAYS);
    return r;
  }

  /** Ô icon loại tệp có màu rõ ràng (PDF đỏ, Word xanh, Excel lục, nén cam, video tím, âm thanh lục...). */
  static Node typeBadge(Item it) {
    String color;
    String icon;
    switch (it.type()) {
      case "VIDEO" -> {
        color = "#7C3AED";
        icon = Icons.VIDEO;
      }
      case "SOUND" -> {
        color = "#16A34A";
        icon = Icons.AUDIO;
      }
      case "IMAGE" -> {
        color = "#0EA5E9";
        icon = Icons.IMAGE;
      }
      default -> {
        color = fileColor(it.name());
        icon = Icons.FILE;
      }
    }
    Node badgeContent;
    if ("FILE".equals(it.type()) && it.name().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
      Label pdf = new Label("PDF");
      pdf.setStyle("-fx-text-fill: white; -fx-font-weight: bold; -fx-font-size: 12px;");
      badgeContent = pdf;
    } else {
      badgeContent = Icons.of(icon, 22, "#FFFFFF");
    }
    StackPane b = new StackPane(badgeContent);
    b.setMinSize(44, 44);
    b.setPrefSize(44, 44);
    b.setMaxSize(44, 44);
    b.setStyle("-fx-background-color: " + color + "; -fx-background-radius: 10;");
    return b;
  }

  private static String fileColor(String name) {
    String n = name.toLowerCase(Locale.ROOT);
    if (n.endsWith(".pdf")) return "#E5484D";
    if (n.matches(".*\\.(docx?|rtf)$")) return "#2B6CD9";
    if (n.matches(".*\\.(xlsx?|csv)$")) return "#1F9D55";
    if (n.matches(".*\\.(pptx?)$")) return "#E8590C";
    if (n.matches(".*\\.(zip|rar|7z|tar|gz)$")) return "#F59E0B";
    if (n.matches(".*\\.(txt|md|log)$")) return "#64748B";
    return "#5B7DB1";
  }

  /** Thanh tiến trình mảnh bo tròn (cao 6px; nền #D6E4FF, phần đã chạy #0068FF) thay cho ProgressBar mặc định của JavaFX. */
  static Node thinBar(javafx.beans.value.ObservableValue<? extends Number> progress, double width) {
    Region track = new Region();
    track.getStyleClass().add("thin-track");
    Region fill = new Region();
    fill.getStyleClass().add("thin-fill");
    fill.setMinHeight(6);
    fill.setMaxHeight(6);
    fill.maxWidthProperty().bind(Bindings.createDoubleBinding(() -> Math.max(0, Math.min(1, progress.getValue().doubleValue())) * width, progress));
    StackPane box = new StackPane(track, fill);
    StackPane.setAlignment(fill, Pos.CENTER_LEFT);
    box.setMinSize(width, 6);
    box.setPrefSize(width, 6);
    box.setMaxSize(width, 6);
    return box;
  }

  static String human(long bytes) {
    if (bytes < 1024) return bytes + " B";
    if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
    return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
  }

  static String mmss(long ms) {
    long s = Math.max(0, ms) / 1000;
    return String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
  }

  /** Tên gợi ý khi lưu: bỏ ký tự cấm của Windows, không bao giờ rỗng. */
  static String safeFileName(String name) {
    String n = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
    return n.isEmpty() ? "tep" : n;
  }
}
