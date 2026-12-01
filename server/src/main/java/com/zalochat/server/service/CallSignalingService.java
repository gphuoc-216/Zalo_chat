package com.zalochat.server.service;

import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.shared.model.UserProfileDTO;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Báo hiệu cuộc gọi thoại 1-1 trên Port 5000 (INVITE → INCOMING → ACCEPT/REJECT → END, BUSY). Server KHÔNG chuyển âm thanh:
 * chỉ trao đổi IP + cổng UDP để hai client gửi thẳng cho nhau. Mỗi user tối đa 1 cuộc gọi tại một thời điểm.
 */
public final class CallSignalingService implements AutoCloseable {

  public record InviteReq(String callId, Long conversationId, Long calleeId, Integer callerUdpPort, Boolean video) {}
  public record AcceptReq(String callId, Integer calleeUdpPort) {}
  public record CallRef(String callId) {}

  public record Incoming(String callId, Long conversationId, UserProfileDTO caller, String callerIp, int callerUdpPort, boolean video) {}
  public record Accepted(String callId, long calleeId, String calleeIp, int calleeUdpPort) {}
  public record Ringing(String callId, String state) {}
  public record Busy(String callId, String reason) {}
  public record Ended(String callId, String reason) {}

  private static final class Call {
    final String id;
    final long callerId;
    final long calleeId;
    boolean active;
    ScheduledFuture<?> ringTimer;

    Call(String id, long callerId, long calleeId) {
      this.id = id;
      this.callerId = callerId;
      this.calleeId = calleeId;
    }

    long other(long me) {
      return me == callerId ? calleeId : callerId;
    }
  }

  // [ÔN TẬP] Đổ chuông tối đa 45 s
  static final long RING_TIMEOUT_MS = 45_000;

  private final ChatService chat;
  private final UserDAO userDao;
  private final GroupService groups;
  private final Map<Long, ClientSession> sessions;
  // [ÔN TẬP] callId -> cuộc gọi
  private final Map<String, Call> calls = new ConcurrentHashMap<>();
  // [ÔN TẬP] userId -> callId: tra nhanh ai đang bận
  private final Map<Long, String> userCall = new ConcurrentHashMap<>(); // userId → callId đang tham gia (gồm cả đang đổ chuông)
  private final ScheduledExecutorService timers =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "call-ring-timeout");
            t.setDaemon(true);
            return t;
          });

  private volatile GroupCallService groupCalls;

  public CallSignalingService(ChatService chat, UserDAO userDao, GroupService groups, Map<Long, ClientSession> sessions) {
    this.chat = chat;
    this.userDao = userDao;
    this.groups = groups;
    this.sessions = sessions;
  }

  /** Người đang ở phòng gọi nhóm bị coi là bận với cuộc gọi 1-1. */
  public void setGroupCalls(GroupCallService g) {
    this.groupCalls = g;
  }

  public boolean inCall(long userId) {
    return userCall.containsKey(userId);
  }

  private boolean inRoom(long userId) {
    GroupCallService g = groupCalls;
    return g != null && g.inRoom(userId);
  }

  /** CALL_INVITE → CALL_BUSY (người nhận offline/đang bận, hoặc mình đang gọi) hoặc CALL_INVITE {state:"RINGING"} + đẩy CALL_INCOMING. */
  public Packet invite(ClientSession s, Packet p) {
    InviteReq r = ChatService.body(p, InviteReq.class);
    // [ÔN TẬP] callId phải là UUID
    String callId = requireCallId(r.callId());
    long me = s.getUserId();
    if (r.calleeId() == null || r.calleeId() == me) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Người nhận không hợp lệ");
    // [ÔN TẬP] Cổng UDP phải trong 1..65535
    requirePort(r.callerUdpPort());
    long callee = r.calleeId();
    if (chat.read(c -> userDao.findProfile(c, callee)).isEmpty()) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Người nhận không tồn tại");
    if (r.conversationId() != null) {
      var members = groups.members(r.conversationId());
      if (!members.contains(me) || !members.contains(callee)) throw ChatService.err(ErrorCode.ERR_CHAT_001, null);
    }
    ClientSession calleeSession = sessions.get(callee);
    // [ÔN TẬP] Người nhận offline -> CALL_BUSY{OFFLINE}
    if (calleeSession == null) return busy(p, callId, "OFFLINE");

    Call call;
    synchronized (this) {
      // [ÔN TẬP] Trong synchronized: kiểm bận + đặt chỗ là 1 bước nguyên tử (2 người cùng gọi 1 người thì 1 người nhận BUSY)
      if (userCall.containsKey(me) || userCall.containsKey(callee) || calls.containsKey(callId) || inRoom(me) || inRoom(callee)) return busy(p, callId, "BUSY");
      call = new Call(callId, me, callee);
      calls.put(callId, call);
      userCall.put(me, callId);
      userCall.put(callee, callId);
      // [ÔN TẬP] Hẹn giờ 45 s: không ai nghe -> NO_ANSWER
      call.ringTimer = timers.schedule(() -> ringTimeout(callId), RING_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }
    UserProfileDTO caller = chat.profile(me);
    // [ÔN TẬP] Đẩy CALL_INCOMING cho B kèm IP (lấy từ socket) + cổng UDP của A (+ cờ video)
    calleeSession.send(Packet.of(null, PacketType.CALL_INCOMING, new Incoming(callId, r.conversationId(), caller, s.remoteIp(), r.callerUdpPort(), Boolean.TRUE.equals(r.video()))));
    // [ÔN TẬP] Trả lời A: đang đổ chuông
    return Packet.of(p.requestId(), PacketType.CALL_INVITE, new Ringing(callId, "RINGING"));
  }

  /** Người nhận nghe máy: báo cho người gọi IP + cổng UDP của mình. */
  public Packet accept(ClientSession s, Packet p) {
    AcceptReq r = ChatService.body(p, AcceptReq.class);
    requirePort(r.calleeUdpPort());
    long me = s.getUserId();
    Call call;
    synchronized (this) {
      call = r.callId() == null ? null : calls.get(r.callId());
      // [ÔN TẬP] Chỉ người được gọi, và cuộc gọi còn đang đổ chuông
      if (call == null || call.calleeId != me || call.active) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Cuộc gọi không còn tồn tại");
      ClientSession caller = sessions.get(call.callerId);
      if (caller == null) {
        remove(call);
        throw ChatService.err(ErrorCode.ERR_CHAT_003, "Người gọi đã ngắt kết nối");
      }
      // [ÔN TẬP] Đánh dấu đang nói chuyện
      call.active = true;
      if (call.ringTimer != null) call.ringTimer.cancel(false);
      // [ÔN TẬP] Báo A: IP + cổng UDP của B -> hai bên bắt đầu gửi UDP thẳng cho nhau
      caller.send(Packet.of(null, PacketType.CALL_ACCEPT, new Accepted(call.id, me, s.remoteIp(), r.calleeUdpPort())));
    }
    return Packet.of(p.requestId(), PacketType.CALL_ACCEPT, new Ringing(call.id, "ACTIVE"));
  }

  /** Người nhận từ chối khi đang đổ chuông (không phản hồi; gói không hợp lệ bị bỏ qua). */
  public Packet reject(ClientSession s, Packet p) {
    Call call = ownedCall(s, p);
    if (call == null || call.calleeId != s.getUserId() || call.active) return null;
    finish(call, call.callerId, PacketType.CALL_REJECT, "REJECTED");
    return null;
  }

  /** Bên nào kết thúc cũng được (người gọi hủy khi đang đổ chuông, hoặc cúp máy khi đang nói). */
  public Packet end(ClientSession s, Packet p) {
    Call call = ownedCall(s, p);
    if (call != null) finish(call, call.other(s.getUserId()), PacketType.CALL_END, "HANGUP");
    return null;
  }

  /** Gọi khi phiên của userId đóng (mất mạng, đăng xuất, bị đá): kết thúc cuộc gọi đang có và báo cho đối phương. */
  public void onDisconnect(ClientSession closed) {
    long uid = closed.getUserId();
    ClientSession current = sessions.get(uid);
    if (current != null && current != closed) return; // user đã đăng nhập lại ở phiên mới: không đụng
    String callId = userCall.get(uid);
    Call call = callId == null ? null : calls.get(callId);
    // [ÔN TẬP] Rớt mạng -> báo bên kia CALL_END{DISCONNECTED}
    if (call != null) finish(call, call.other(uid), PacketType.CALL_END, "DISCONNECTED");
  }

  private void ringTimeout(String callId) {
    Call call = calls.get(callId);
    if (call == null || call.active) return;
    // [ÔN TẬP] Hết 45 s không ai nghe
    Packet end = Packet.of(null, PacketType.CALL_END, new Ended(callId, "NO_ANSWER"));
    synchronized (this) {
      if (!remove(call)) return;
    }
    push(call.callerId, end);
    push(call.calleeId, end);
  }

  private Call ownedCall(ClientSession s, Packet p) {
    String id = ChatService.body(p, CallRef.class).callId();
    Call call = id == null ? null : calls.get(id);
    long me = s.getUserId();
    return call != null && (call.callerId == me || call.calleeId == me) ? call : null;
  }

  private void finish(Call call, long notify, PacketType type, String reason) {
    synchronized (this) {
      if (!remove(call)) return;
    }
    push(notify, Packet.of(null, type, new Ended(call.id, reason)));
  }

  /** @return true nếu cuộc gọi vẫn còn và vừa được gỡ. */
  private boolean remove(Call call) {
    // [ÔN TẬP] remove có điều kiện: chỉ thành công 1 lần -> không báo kết thúc 2 lần
    if (!calls.remove(call.id, call)) return false;
    userCall.remove(call.callerId, call.id);
    userCall.remove(call.calleeId, call.id);
    if (call.ringTimer != null) call.ringTimer.cancel(false);
    return true;
  }

  private void push(long userId, Packet pkt) {
    ClientSession cs = sessions.get(userId);
    if (cs != null) cs.send(pkt);
  }

  private static Packet busy(Packet p, String callId, String reason) {
    return Packet.of(p.requestId(), PacketType.CALL_BUSY, new Busy(callId, reason));
  }

  private static String requireCallId(String id) {
    try {
      if (id != null && id.length() == 36) return UUID.fromString(id).toString();
    } catch (IllegalArgumentException ignored) {
      // rơi xuống lỗi chung bên dưới
    }
    throw ChatService.err(ErrorCode.ERR_CHAT_002, "callId phải là UUID");
  }

  private static void requirePort(Integer port) {
    if (port == null || port < 1 || port > 65_535) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Cổng UDP không hợp lệ");
  }

  @Override
  public void close() {
    timers.shutdownNow();
  }
}
