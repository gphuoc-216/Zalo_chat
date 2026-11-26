package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.client.media.ScreenShareManager;
import com.zalochat.client.network.TlsBinaryClient;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.stage.Window;

/**
 * Điều phối chia sẻ màn hình: báo hiệu START/STOP/STATE (Port 5000), đẩy khung hình (Port 5001, {@link ScreenShareManager}) khi mình phát,
 * nhận khung hình ({@link ScreenShareViewerPane}) khi mình xem. Mọi phương thức chạy trên FX thread.
 */
final class ScreenShareController {

  /** Ai đang trình chiếu trong một hội thoại (theo SCREEN_SHARE_STATE). */
  record Sharer(long userId, String name) {}

  private final ClientApp app;
  private final Supplier<Window> owner;
  private final Consumer<String> toast;
  private final Runnable onChange;
  private final LongSupplier myId;

  private final Map<Long, Sharer> active = new HashMap<>();
  private Long ownConv; // hội thoại mình đang phát
  private ScreenShareManager manager;
  private ScreenShareViewerPane viewer;
  private ScreenShareSelfPreviewStage preview; // cửa sổ nổi xem trước màn hình mình đang chia sẻ
  private TlsBinaryClient.ScreenSubscription subscription;
  private long viewedConv;

  ScreenShareController(ClientApp app, Supplier<Window> owner, Consumer<String> toast, Runnable onChange, LongSupplier myId) {
    this.app = app;
    this.owner = owner;
    this.toast = toast;
    this.onChange = onChange;
    this.myId = myId;
  }

  Sharer sharerOf(long conversationId) {
    return active.get(conversationId);
  }

  boolean isSharing(long conversationId) {
    return ownConv != null && ownConv == conversationId;
  }

  // ------------------------------------------------------------- người phát

  void toggle(long conversationId) {
    if (isSharing(conversationId)) stopOwn(true);
    else startOwn(conversationId);
  }

  private void startOwn(long conv) {
    if (ownConv != null) {
      toast.accept("Bạn đang chia sẻ màn hình ở một hội thoại khác");
      return;
    }
    app.async(
        () -> {
          ScreenShareManager.FrameSource src = ScreenShareManager.robotSource(); // kiểm tra máy chụp được màn hình TRƯỚC khi báo Server
          Packet r = app.request(PacketType.SCREEN_SHARE_START, Map.of("conversationId", conv));
          if (r.type() != PacketType.SCREEN_SHARE_STATE) return new Object[] {r, null};
          try {
            TlsBinaryClient.ScreenPush push = app.media().openScreenPush(conv);
            ScreenShareManager m = new ScreenShareManager(push, src, msg -> Platform.runLater(() -> failOwn(conv, msg)));
            return new Object[] {r, m}; // chưa start: FX thread gắn cửa sổ xem trước vào manager rồi mới chạy
          } catch (Exception e) { // đã START nhưng không mở được kênh khung hình: hủy phiên để người khác còn chia sẻ được
            app.fire(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", conv));
            throw e;
          }
        },
        res -> {
          Packet r = (Packet) res[0];
          if (res[1] == null) {
            toast.accept(ClientApp.errorMessage(r));
            return;
          }
          manager = (ScreenShareManager) res[1];
          ownConv = conv;
          active.put(conv, new Sharer(myId.getAsLong(), "Bạn"));
          preview = new ScreenShareSelfPreviewStage(() -> stopOwn(true));
          manager.setOnFrame(preview::offerFrame);
          manager.start();
          preview.show();
          onChange.run(); // banner trong khung chat đã nói "Bạn đang chia sẻ màn hình" — không toast thêm để khỏi lặp
        },
        ex -> toast.accept("Không bắt đầu được chia sẻ màn hình: " + ClientApp.describe(ex)));
  }

  private void failOwn(long conv, String message) {
    if (!isSharing(conv)) return;
    toast.accept(message);
    stopOwn(true);
  }

  private void stopOwn(boolean tellServer) {
    Long conv = ownConv;
    ScreenShareManager m = manager;
    ownConv = null;
    manager = null;
    closePreview();
    if (conv != null) {
      active.remove(conv);
      if (tellServer) app.fire(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", conv));
    }
    if (m != null) app.executor().execute(m::close);
    onChange.run();
  }

  private void closePreview() {
    ScreenShareSelfPreviewStage p = preview;
    preview = null;
    if (p != null) p.close();
  }

  /** "Hiện xem trước": mở lại cửa sổ nổi nếu người dùng đã ẩn/thu gọn. */
  void showPreview() {
    if (preview != null) preview.reveal();
  }

  // ---------------------------------------------------------------- người xem

  void watch(long conv) {
    Sharer s = active.get(conv);
    if (s == null || viewer != null) return;
    app.async(
        () -> app.media().openScreenSubscribe(conv),
        sub -> {
          if (viewer != null || !active.containsKey(conv)) { // đã mở chỗ khác / phiên vừa dừng
            sub.close();
            return;
          }
          subscription = sub;
          viewedConv = conv;
          ScreenShareViewerPane pane = new ScreenShareViewerPane(owner.get(), s.name(), this::closeViewer);
          viewer = pane;
          pane.show();
          app.executor().execute(() -> {
            try {
              for (byte[] f; (f = sub.readFrame()) != null; ) pane.offerFrame(f);
            } catch (java.io.IOException e) {
              // kênh đứt: đóng cửa sổ xem bên dưới
            } finally {
              Platform.runLater(() -> {
                if (viewer == pane) closeViewer();
              });
            }
          });
        },
        ex -> toast.accept("Không xem được màn hình: " + ClientApp.describe(ex)));
  }

  private void closeViewer() {
    ScreenShareViewerPane pane = viewer;
    TlsBinaryClient.ScreenSubscription sub = subscription;
    viewer = null;
    subscription = null;
    viewedConv = 0;
    if (sub != null) sub.close(); // đánh thức luồng đang chờ khung hình
    if (pane != null) pane.close();
  }

  // ------------------------------------------------------------------ push

  /** SCREEN_SHARE_STATE từ Server (hội thoại có người bắt đầu / dừng chia sẻ). */
  void onState(JsonNode n) {
    long conv = n.path("conversationId").asLong();
    if (n.path("sharing").asBoolean()) {
      long sharer = n.path("sharerId").asLong();
      active.put(conv, new Sharer(sharer, n.path("sharerName").asText("?")));
    } else {
      active.remove(conv);
      if (isSharing(conv)) stopOwn(false); // Server đã dừng phiên của mình (đứt kết nối, bị dừng...)
      if (viewedConv == conv) {
        closeViewer();
        toast.accept("Chia sẻ màn hình đã kết thúc");
      }
    }
    onChange.run();
  }

  /** Mất kết nối tới Server: Server đã dọn mọi phiên của mình. */
  void onConnectionLost() {
    closeViewer();
    if (ownConv != null) stopOwn(false);
    active.clear();
    onChange.run();
  }

  /** Đăng xuất / bị đá / đóng cửa sổ: dừng phát, đóng cửa sổ xem, giải phóng kênh 5001 (đồng bộ). */
  void shutdown() {
    Long conv = ownConv;
    ScreenShareManager m = manager;
    ownConv = null;
    manager = null;
    active.clear();
    closePreview();
    if (conv != null) app.fire(PacketType.SCREEN_SHARE_STOP, Map.of("conversationId", conv));
    if (m != null) m.close();
    closeViewer();
  }
}
