package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.client.media.ScreenShareManager;
import com.zalochat.client.network.TlsBinaryClient;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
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

  private final Map<Long, Map<Long, Sharer>> active = new HashMap<>(); // conv → (người phát → tên), giữ thứ tự bắt đầu
  private Long ownConv; // hội thoại mình đang phát
  private ScreenShareManager manager;
  private ScreenShareSelfPreviewStage preview; // cửa sổ nổi xem trước màn hình mình đang chia sẻ
  private record ViewKey(long conv, long sharer) {}
  private record Viewing(ScreenShareViewerPane pane, TlsBinaryClient.ScreenSubscription sub) {}
  private final Map<ViewKey, Viewing> viewers = new HashMap<>(); // nhiều cửa sổ xem cùng lúc (phòng họp)

  ScreenShareController(ClientApp app, Supplier<Window> owner, Consumer<String> toast, Runnable onChange, LongSupplier myId) {
    this.app = app;
    this.owner = owner;
    this.toast = toast;
    this.onChange = onChange;
    this.myId = myId;
  }

  /** Mọi người đang phát trong hội thoại (gồm cả mình), theo thứ tự bắt đầu. */
  List<Sharer> sharersOf(long conversationId) {
    Map<Long, Sharer> m = active.get(conversationId);
    return m == null ? List.of() : new ArrayList<>(m.values());
  }

  /** Người khác (không phải mình) đang phát trong hội thoại. */
  List<Sharer> othersOf(long conversationId) {
    long me = myId.getAsLong();
    return sharersOf(conversationId).stream().filter(x -> x.userId() != me).toList();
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
          // [ÔN TẬP] Kiểm máy chụp được màn hình TRƯỚC khi báo Server
          ScreenShareManager.FrameSource src = ScreenShareManager.robotSource(); // kiểm tra máy chụp được màn hình TRƯỚC khi báo Server
          // [ÔN TẬP] Port 5000: xin bắt đầu chia sẻ
          Packet r = app.request(PacketType.SCREEN_SHARE_START, Map.of("conversationId", conv));
          if (r.type() != PacketType.SCREEN_SHARE_STATE) return new Object[] {r, null};
          try {
            // [ÔN TẬP] Port 5001: mở kênh đẩy khung (OpCode 0x04)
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
          put(conv, new Sharer(myId.getAsLong(), "Bạn"));
          preview = new ScreenShareSelfPreviewStage(() -> stopOwn(true));
          // [ÔN TẬP] Nối khung chụp được vào cửa sổ PiP
          manager.setOnFrame(preview::offerFrame);
          // [ÔN TẬP] Bắt đầu luồng chụp 6 FPS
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
      remove(conv, myId.getAsLong());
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

  /** Mở cửa sổ xem cho MỌI người khác đang phát trong hội thoại (mỗi người 1 cửa sổ). */
  void watch(long conv) {
    for (Sharer x : othersOf(conv)) watch(conv, x);
  }

  void watch(long conv, Sharer s) {
    ViewKey key = new ViewKey(conv, s.userId());
    Viewing open = viewers.get(key);
    if (open != null) {
      open.pane().show();
      return;
    }
    viewers.put(key, null); // giữ chỗ: chặn mở trùng khi đang kết nối
    app.async(
        () -> app.media().openScreenSubscribe(conv, s.userId()),
        sub -> {
          if (!viewers.containsKey(key) || viewers.get(key) != null || !isActive(conv, s.userId())) { // đã đóng / phiên vừa dừng
            if (viewers.get(key) == null) viewers.remove(key);
            sub.close();
            return;
          }
          ScreenShareViewerPane pane = new ScreenShareViewerPane(owner.get(), s.name(), () -> closeViewer(key));
          viewers.put(key, new Viewing(pane, sub));
          pane.show();
          app.executor().execute(() -> {
            try {
              // [ÔN TẬP] Người xem: đọc khung liên tục; null = phiên hết
              for (byte[] f; (f = sub.readFrame()) != null; ) pane.offerFrame(f);
            } catch (java.io.IOException e) {
              // kênh đứt: đóng cửa sổ xem bên dưới
            } finally {
              Platform.runLater(() -> {
                Viewing v = viewers.get(key);
                if (v != null && v.pane() == pane) closeViewer(key);
              });
            }
          });
        },
        ex -> {
          viewers.remove(key);
          toast.accept("Không xem được màn hình: " + ClientApp.describe(ex));
        });
  }

  private void closeViewer(ViewKey key) {
    Viewing v = viewers.remove(key);
    if (v == null) return;
    v.sub().close(); // đánh thức luồng đang chờ khung hình
    v.pane().close();
  }

  private void closeAllViewers() {
    for (ViewKey k : new ArrayList<>(viewers.keySet())) closeViewer(k);
    viewers.clear();
  }

  private boolean isActive(long conv, long sharer) {
    Map<Long, Sharer> m = active.get(conv);
    return m != null && m.containsKey(sharer);
  }

  private void put(long conv, Sharer s) {
    active.computeIfAbsent(conv, k -> new LinkedHashMap<>()).put(s.userId(), s);
  }

  private void remove(long conv, long sharer) {
    Map<Long, Sharer> m = active.get(conv);
    if (m == null) return;
    m.remove(sharer);
    if (m.isEmpty()) active.remove(conv);
  }

  // ------------------------------------------------------------------ push

  /** Hook: phòng họp tự mở màn hình của người vừa bắt đầu chia sẻ. */
  private java.util.function.LongPredicate autoWatch = conv -> false;

  void setAutoWatch(java.util.function.LongPredicate p) {
    autoWatch = p;
  }

  /** SCREEN_SHARE_STATE từ Server (một người bắt đầu / dừng chia sẻ trong hội thoại). */
  void onState(JsonNode n) {
    long conv = n.path("conversationId").asLong();
    long sharer = n.path("sharerId").asLong();
    long me = myId.getAsLong();
    if (n.path("sharing").asBoolean()) {
      Sharer s = new Sharer(sharer, sharer == me ? "Bạn" : n.path("sharerName").asText("?"));
      put(conv, s);
      if (sharer != me && autoWatch.test(conv)) watch(conv, s);
    } else if (n.hasNonNull("sharerId")) {
      remove(conv, sharer);
      if (sharer == me && isSharing(conv)) stopOwn(false); // Server đã dừng phiên của mình (đứt kết nối...)
      if (viewers.get(new ViewKey(conv, sharer)) != null) {
        closeViewer(new ViewKey(conv, sharer));
        toast.accept(n.path("sharerName").asText("Người dùng") + " đã dừng chia sẻ màn hình");
      }
    }
    onChange.run();
  }

  /** Mất kết nối tới Server: Server đã dọn mọi phiên của mình. */
  void onConnectionLost() {
    closeAllViewers();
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
    closeAllViewers();
  }
}
