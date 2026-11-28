package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.client.media.VoiceCallManager;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.stage.Window;

/**
 * Phòng họp của hội thoại: thoại nhiều người (GROUP_CALL_* trên Port 5000, âm thanh UDP mesh qua {@link VoiceCallManager}) + chia sẻ màn hình
 * nhiều người cùng lúc (ủy quyền {@link ScreenShareController}). Mọi phương thức chạy trên FX thread.
 */
final class GroupCallController {

  record Participant(long userId, String name, String ip, int udpPort) {}

  private final ClientApp app;
  private final Supplier<Window> owner;
  private final Consumer<String> toast;
  private final Runnable onChange;
  private final LongSupplier myId;
  private final ScreenShareController shares;
  private final Map<Long, List<Participant>> rooms = new HashMap<>(); // conv → người đang trong phòng (theo GROUP_CALL_STATE)

  private Long joinedConv; // != null: mình đang ở phòng (kể cả đang kết nối)
  private String joinedTitle = "";
  private VoiceCallManager mgr;
  private GroupCallDialog dialog;

  GroupCallController(ClientApp app, Supplier<Window> owner, Consumer<String> toast, Runnable onChange, LongSupplier myId, ScreenShareController shares) {
    this.app = app;
    this.owner = owner;
    this.toast = toast;
    this.onChange = onChange;
    this.myId = myId;
    this.shares = shares;
    shares.setAutoWatch(conv -> joinedConv != null && joinedConv == conv); // đang họp: tự mở màn hình người vừa chia sẻ
  }

  List<Participant> participants(long conv) {
    return rooms.getOrDefault(conv, List.of());
  }

  boolean inRoom() {
    return joinedConv != null;
  }

  boolean inRoom(long conv) {
    return joinedConv != null && joinedConv == conv;
  }

  // ---------------------------------------------------------------- vào / rời

  void join(long conv, String title, boolean oneToOneBusy) {
    if (joinedConv != null) {
      if (joinedConv == conv && dialog != null) dialog.show();
      else toast.accept("Bạn đang ở một cuộc gọi nhóm khác");
      return;
    }
    if (oneToOneBusy) {
      toast.accept("Bạn đang trong một cuộc gọi khác");
      return;
    }
    joinedConv = conv;
    joinedTitle = title;
    VoiceCallManager m = new VoiceCallManager(VoiceCallManager.systemDevices(), msg -> Platform.runLater(() -> fail(conv, msg)));
    mgr = m;
    dialog = new GroupCallDialog(owner.get(), title, new GroupCallDialog.Actions(
        () -> leave(conv),
        muted -> {
          VoiceCallManager cur = mgr;
          if (cur != null) cur.setMuted(muted);
        },
        () -> shares.toggle(conv),
        () -> shares.watch(conv)));
    dialog.setStatus("Đang kết nối...");
    dialog.show();
    app.async(
        () -> app.request(PacketType.GROUP_CALL_JOIN, Map.of("conversationId", conv, "udpPort", m.open())),
        reply -> {
          if (!inRoom(conv) || mgr != m) return;
          if (reply.type() != PacketType.GROUP_CALL_STATE) {
            endLocal(ClientApp.errorMessage(reply));
            return;
          }
          List<Participant> ps = parse(reply.payload());
          rooms.put(conv, ps);
          List<InetSocketAddress> peers = peersOf(ps);
          app.executor().execute(() -> {
            boolean ok = m.start(peers);
            Platform.runLater(() -> {
              if (ok && mgr == m) refreshDialog();
            });
          });
          onChange.run();
          shares.watch(conv); // vào phòng: mở luôn màn hình những người đang chia sẻ
        },
        ex -> {
          if (inRoom(conv) && mgr == m) endLocal(ClientApp.describe(ex));
        });
  }

  private void leave(long conv) {
    if (!inRoom(conv)) return;
    app.fire(PacketType.GROUP_CALL_LEAVE, Map.of("conversationId", conv));
    if (shares.isSharing(conv)) shares.toggle(conv); // rời họp thì dừng chia sẻ màn hình của mình
    release();
  }

  private void fail(long conv, String message) {
    if (!inRoom(conv)) return;
    app.fire(PacketType.GROUP_CALL_LEAVE, Map.of("conversationId", conv));
    endLocal(message);
  }

  private void endLocal(String message) {
    release();
    if (message != null) toast.accept(message);
  }

  private void release() {
    Long conv = joinedConv;
    VoiceCallManager m = mgr;
    GroupCallDialog d = dialog;
    joinedConv = null;
    mgr = null;
    dialog = null;
    if (conv != null) { // bỏ mình khỏi danh sách cục bộ ngay, không đợi push
      long me = myId.getAsLong();
      rooms.computeIfPresent(conv, (k, v) -> {
        List<Participant> rest = v.stream().filter(x -> x.userId() != me).toList();
        return rest.isEmpty() ? null : rest;
      });
    }
    if (d != null) d.close();
    if (m != null) app.executor().execute(m::close); // close() chờ luồng âm thanh dừng: không chặn FX thread
    onChange.run();
  }

  // ------------------------------------------------------------------ push

  /** GROUP_CALL_STATE: ai đang ở phòng của hội thoại (có người vào / rời). */
  void onState(JsonNode n) {
    long conv = n.path("conversationId").asLong();
    List<Participant> before = rooms.getOrDefault(conv, List.of());
    List<Participant> ps = parse(n);
    if (ps.isEmpty()) rooms.remove(conv);
    else rooms.put(conv, ps);
    long me = myId.getAsLong();
    if (inRoom(conv)) {
      VoiceCallManager m = mgr;
      if (m != null) m.setPeers(peersOf(ps));
      refreshDialog();
    } else if (before.isEmpty() && !ps.isEmpty() && ps.stream().noneMatch(x -> x.userId() == me)) {
      toast.accept(ps.get(0).name() + " đã bắt đầu cuộc gọi nhóm");
    }
    onChange.run();
  }

  private void refreshDialog() {
    if (dialog == null || joinedConv == null) return;
    List<String> names = new ArrayList<>();
    long me = myId.getAsLong();
    for (Participant p : participants(joinedConv)) names.add(p.userId() == me ? p.name() + " (Bạn)" : p.name());
    dialog.setParticipants(names);
    dialog.setSharing(shares.isSharing(joinedConv));
    dialog.setStatus(names.size() <= 1 ? "Đang chờ người khác tham gia..." : names.size() + " người trong cuộc gọi");
  }

  /** Gọi khi trạng thái chia sẻ màn hình đổi (để cập nhật nút trong phòng họp). */
  void onShareChanged() {
    refreshDialog();
  }

  private List<InetSocketAddress> peersOf(List<Participant> ps) {
    long me = myId.getAsLong();
    List<InetSocketAddress> out = new ArrayList<>();
    for (Participant p : ps) {
      if (p.userId() != me && !p.ip().isEmpty()) out.add(new InetSocketAddress(p.ip(), p.udpPort()));
    }
    return out;
  }

  private static List<Participant> parse(JsonNode n) {
    List<Participant> out = new ArrayList<>();
    for (JsonNode p : n.path("participants")) {
      out.add(new Participant(p.path("userId").asLong(), p.path("displayName").asText("?"), p.path("ip").asText(""), p.path("udpPort").asInt()));
    }
    return out;
  }

  // ------------------------------------------------------------- vòng đời

  /** Mất kết nối: Server đã cho mình rời phòng. */
  void onConnectionLost() {
    if (joinedConv != null) endLocal("Mất kết nối - đã rời cuộc gọi nhóm");
    rooms.clear();
    onChange.run();
  }

  /** Đăng xuất / đóng app: rời phòng và giải phóng ngay (đồng bộ). */
  void shutdown() {
    Long conv = joinedConv;
    VoiceCallManager m = mgr;
    GroupCallDialog d = dialog;
    joinedConv = null;
    mgr = null;
    dialog = null;
    rooms.clear();
    if (conv != null) app.fire(PacketType.GROUP_CALL_LEAVE, Map.of("conversationId", conv));
    if (d != null) d.close();
    if (m != null) m.close();
  }

  /** Dùng cho hành động "mở lại phòng" khi cửa sổ bị che. */
  void showDialog() {
    if (dialog != null) dialog.show();
  }
}
