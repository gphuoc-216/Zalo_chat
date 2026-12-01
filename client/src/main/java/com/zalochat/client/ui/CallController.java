package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.client.media.CameraCapture;
import com.zalochat.client.media.VoiceCallManager;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.stage.Window;

/**
 * Điều phối 1 cuộc gọi thoại tại một thời điểm: báo hiệu qua Port 5000 (CALL_*), âm thanh qua {@link VoiceCallManager} (UDP), giao diện {@link VoiceCallDialog}.
 * Mọi phương thức chạy trên FX thread; việc mở micro/loa/socket chạy ở luồng nền. Lỗi thiết bị → thông báo thân thiện + tự gửi CALL_END, không crash.
 */
final class CallController {

  private final ClientApp app;
  private final Supplier<Window> owner;
  private final Consumer<String> toast;
  private final Supplier<ClientApp.UserInfo> meSupplier;

  private String callId; // != null: đang có cuộc gọi (đổ chuông hoặc đang nói)
  private VoiceCallManager mgr;
  private CallDialog dialog;
  private CameraCapture camera; // chỉ có ở cuộc gọi video đã kết nối
  private String peerName = "";
  private String peerIp; // chỉ có ở cuộc gọi đến (từ CALL_INCOMING)
  private int peerPort;

  CallController(ClientApp app, Supplier<Window> owner, Consumer<String> toast, Supplier<ClientApp.UserInfo> meSupplier) {
    this.app = app;
    this.owner = owner;
    this.toast = toast;
    this.meSupplier = meSupplier;
  }

  boolean inCall() {
    return callId != null;
  }

  // ------------------------------------------------------------ cuộc gọi đi

  void startCall(long peerId, String name, Long conversationId) {
    startCall(peerId, name, conversationId, false);
  }

  void startCall(long peerId, String name, Long conversationId, boolean isVideo) {
    if (callId != null) {
      toast.accept("Bạn đang trong một cuộc gọi khác");
      return;
    }
    String id = UUID.randomUUID().toString();
    begin(id, name, false, peerId, isVideo);
    VoiceCallManager m = mgr;
    app.async(
        () -> {
          int port = m.open();
          Map<String, Object> body = new HashMap<>();
          body.put("callId", id);
          body.put("conversationId", conversationId);
          body.put("calleeId", peerId);
          body.put("callerUdpPort", port);
          body.put("video", isVideo);
          return app.request(PacketType.CALL_INVITE, body);
        },
        reply -> {
          if (!id.equals(callId)) { // người dùng đã cúp trước khi server kịp trả lời
            if (reply.type() == PacketType.CALL_INVITE) app.fire(PacketType.CALL_END, Map.of("callId", id));
            return;
          }
          switch (reply.type()) {
            case CALL_INVITE -> dialog.setRinging();
            case CALL_BUSY -> endLocal("OFFLINE".equals(reply.payload().path("reason").asText()) ? name + " hiện không online" : name + " đang bận cuộc gọi khác");
            default -> endLocal(ClientApp.errorMessage(reply));
          }
        },
        ex -> {
          if (id.equals(callId)) endLocal(ClientApp.describe(ex));
        });
  }

  // ------------------------------------------------------------------ push

  /** CALL_INCOMING / CALL_ACCEPT / CALL_REJECT / CALL_END do Server đẩy tới. */
  void onPush(Packet p) {
    JsonNode n = p.payload();
    String id = n.path("callId").asText("");
    switch (p.type()) {
      case CALL_INCOMING -> {
        if (callId != null) { // đang bận (Server thường đã chặn): từ chối lịch sự
          app.fire(PacketType.CALL_REJECT, Map.of("callId", id));
          return;
        }
        peerIp = n.path("callerIp").asText();
        peerPort = n.path("callerUdpPort").asInt();
        boolean isVideo = n.path("video").asBoolean(false);
        begin(id, n.path("caller").path("displayName").asText("?"), true, n.path("caller").path("userId").asLong(), isVideo);
      }
      case CALL_ACCEPT -> {
        if (id.equals(callId)) connect(n.path("calleeIp").asText(), n.path("calleeUdpPort").asInt());
      }
      case CALL_REJECT -> {
        if (id.equals(callId)) endLocal(peerName + " đã từ chối cuộc gọi");
      }
      case CALL_END -> {
        if (id.equals(callId)) endLocal(endReason(n.path("reason").asText()));
      }
      default -> { }
    }
  }

  private static String endReason(String reason) {
    return switch (reason) {
      case "NO_ANSWER" -> "Không ai nghe máy";
      case "DISCONNECTED" -> "Đối phương bị mất kết nối";
      default -> "Cuộc gọi đã kết thúc";
    };
  }

  // ------------------------------------------------------------- hành động UI

  private void begin(String id, String name, boolean incoming, long peerId, boolean isVideo) {
    callId = id;
    peerName = name;
    mgr = new VoiceCallManager(VoiceCallManager.systemDevices(), msg -> Platform.runLater(() -> fail(id, msg)));
    VoiceCallDialog.Actions actions =
        new VoiceCallDialog.Actions(() -> accept(id), () -> reject(id), () -> hangup(id), muted -> {
          VoiceCallManager m = mgr;
          if (m != null) m.setMuted(muted);
        });
    if (isVideo) {
      ClientApp.UserInfo me = meSupplier == null ? null : meSupplier.get();
      String myName = me == null ? "Bạn" : (me.displayName() != null && !me.displayName().isBlank() ? me.displayName() : me.username());
      long myId = me == null ? 0L : me.userId();
      dialog = new VideoCallDialog(owner.get(), name, peerId, myName, myId, incoming, actions);
    } else {
      dialog = new VoiceCallDialog(owner.get(), name, peerId, incoming, actions);
    }
    dialog.show();
  }

  private void accept(String id) {
    if (!id.equals(callId)) return;
    VoiceCallManager m = mgr;
    dialog.showInCallButtons();
    dialog.setStatus("Đang kết nối...");
    app.async(
        () -> app.request(PacketType.CALL_ACCEPT, Map.of("callId", id, "calleeUdpPort", m.open())),
        reply -> {
          if (!id.equals(callId)) return;
          if (reply.type() == PacketType.CALL_ACCEPT) connect(peerIp, peerPort);
          else endLocal(ClientApp.errorMessage(reply));
        },
        ex -> {
          if (id.equals(callId)) endLocal(ClientApp.describe(ex));
        });
  }

  private void reject(String id) {
    if (!id.equals(callId)) return;
    app.fire(PacketType.CALL_REJECT, Map.of("callId", id));
    release();
  }

  private void hangup(String id) {
    if (!id.equals(callId)) return;
    app.fire(PacketType.CALL_END, Map.of("callId", id));
    release();
  }

  /** Bắt đầu gửi/nhận UDP tới đối phương. Mở micro/loa ở luồng nền; thất bại → VoiceCallManager gọi onError → {@link #fail}. */
  private void connect(String ip, int port) {
    String id = callId;
    VoiceCallManager m = mgr;
    dialog.setStatus("Đang kết nối âm thanh...");
    app.executor().execute(() -> {
      boolean ok = m.start(ip, port);
      Platform.runLater(() -> {
        if (ok && id.equals(callId)) {
          dialog.setConnected();
          if (dialog instanceof VideoCallDialog v) startCamera(id, m, v);
        }
      });
    });
  }

  /** Lỗi thiết bị/âm thanh: báo thân thiện, gửi CALL_END cho đối phương, giải phóng tài nguyên. */
  private void fail(String id, String message) {
    if (!id.equals(callId)) return;
    app.fire(PacketType.CALL_END, Map.of("callId", id));
    endLocal(message);
  }

  /** Kết thúc do Server/đối phương/lỗi (không cần báo lại Server). */
  private void endLocal(String message) {
    release();
    if (message != null) toast.accept(message);
  }

  /** Video Call: hình đối phương (UDP) -> khung lớn; camera của mình -> gửi UDP + ô PiP. Không có camera thì vẫn nói chuyện bình thường. */
  private void startCamera(String id, VoiceCallManager m, VideoCallDialog v) {
    m.setVideoListener(v::offerRemoteFrame);
    CameraCapture cam = new CameraCapture(
        jpeg -> {
          m.sendVideo(jpeg);
          v.offerLocalFrame(jpeg);
        },
        msg -> Platform.runLater(() -> {
          if (id.equals(callId)) toast.accept(msg);
        }));
    v.setOnCamera(cam::setPaused);
    camera = cam;
    cam.start();
  }

  private void stopCamera() {
    CameraCapture c = camera;
    camera = null;
    if (c != null) app.executor().execute(c::close); // close() chờ luồng camera dừng: không chặn FX thread
  }

  private void release() {
    VoiceCallManager m = mgr;
    CallDialog d = dialog;
    callId = null;
    mgr = null;
    dialog = null;
    stopCamera();
    if (d != null) d.close();
    if (m != null) app.executor().execute(m::close); // close() chờ luồng âm thanh dừng: không chặn FX thread
  }

  /** Mất kết nối tới Server: cuộc gọi bị Server hủy nên dừng luôn UDP. */
  void onConnectionLost() {
    if (callId != null) endLocal("Mất kết nối - cuộc gọi đã kết thúc");
  }

  /** Đăng xuất / bị đá / đóng cửa sổ: cúp máy và giải phóng ngay (đồng bộ). */
  void shutdown() {
    String id = callId;
    VoiceCallManager m = mgr;
    CallDialog d = dialog;
    callId = null;
    mgr = null;
    dialog = null;
    if (id != null) app.fire(PacketType.CALL_END, Map.of("callId", id));
    CameraCapture c = camera;
    camera = null;
    if (c != null) c.close(); // đóng app: tắt đèn camera ngay
    if (d != null) d.close();
    if (m != null) m.close();
  }
}
