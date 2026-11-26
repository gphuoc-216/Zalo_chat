package com.zalochat.client.ui;

import com.zalochat.client.ClientApp;
import java.util.List;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.layout.VBox;

/** Cầu nối test → lớp package-private MediaBubbles. */
public final class MediaBubblesProbe {

  private MediaBubblesProbe() {}

  /** @return số node đã dựng; ném lỗi nếu binding/CSS sai. */
  public static int buildAll() {
    MediaBubbles mb = new MediaBubbles(new ClientApp(), () -> null);
    MediaBubbles.State st = new MediaBubbles.State();
    List<Node> nodes = List.of(
        mb.build(new MediaBubbles.Item("f1", "FILE", "bao-cao.pdf", "application/octet-stream", 2_450_120, "x", false, null, null, null)),
        mb.build(new MediaBubbles.Item("i1", "IMAGE", "a.png", "image/png", 5000, "x", false, null, 800, 600)),
        mb.build(new MediaBubbles.Item("i2", "IMAGE", "b.webp", "image/webp", 5000, "x", false, null, null, null)),
        mb.build(new MediaBubbles.Item("v1", "VIDEO", "demo.mp4", "video/mp4", 18_450_200, "x", false, 45_200, 1280, 720)),
        mb.build(new MediaBubbles.Item("s1", "SOUND", "voice.wav", "audio/wav", 32_000, "x", false, 5_000, null, null)),
        mb.uploading(new MediaBubbles.Item(null, "FILE", "dang-gui.zip", "application/zip", 1000, "", false, null, null, null), st, () -> {}));
    Scene scene = new Scene(new VBox(nodes.toArray(new Node[0])), 500, 800);
    scene.getStylesheets().add(MediaBubblesProbe.class.getResource("/zalochat.css").toExternalForm());
    scene.getRoot().applyCss();
    scene.getRoot().layout();
    st.progress.set(0.5);
    st.status.set("50%");
    LanUdpPane lan = new LanUdpPane("smoke", () -> {});
    Scene lanScene = new Scene((javafx.scene.Parent) lan.view(), 900, 600);
    lanScene.getStylesheets().add(MediaBubblesProbe.class.getResource("/zalochat.css").toExternalForm());
    lanScene.getRoot().applyCss();
    lanScene.getRoot().layout();
    lan.close(); // đóng sạch dù socket còn đang mở ở luồng nền
    lan.close();
    return nodes.size();
  }
}