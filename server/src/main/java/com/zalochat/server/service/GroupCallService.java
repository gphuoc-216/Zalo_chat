package com.zalochat.server.service;

import com.zalochat.server.network.ClientSession;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phòng gọi thoại nhiều người theo hội thoại (phòng họp). Server KHÔNG chuyển âm thanh: chỉ giữ danh sách người trong phòng kèm IP + cổng UDP,
 * mỗi client tự gửi âm thanh tới tất cả người còn lại (mesh). Mỗi user ở tối đa 1 phòng và không đồng thời gọi 1-1.
 */
public final class GroupCallService {

  public record JoinReq(Long conversationId, Integer udpPort) {}
  public record ConvReq(Long conversationId) {}
  public record Participant(long userId, String displayName, String ip, int udpPort) {}
  public record State(long conversationId, List<Participant> participants) {}

  public static final int MAX_PARTICIPANTS = 8;

  private final ChatService chat;
  private final GroupService groups;
  private final Map<Long, ClientSession> sessions;
  private final Map<Long, Map<Long, Participant>> rooms = new ConcurrentHashMap<>(); // conv → (userId → người tham gia), giữ thứ tự vào phòng
  private final Map<Long, Long> userRoom = new ConcurrentHashMap<>(); // userId → conv
  private volatile CallSignalingService calls;

  public GroupCallService(ChatService chat, GroupService groups, Map<Long, ClientSession> sessions) {
    this.chat = chat;
    this.groups = groups;
    this.sessions = sessions;
  }

  /** Gắn sau khi tạo để chặn chéo: đang gọi 1-1 thì không vào phòng được. */
  public void setCalls(CallSignalingService calls) {
    this.calls = calls;
  }

  public boolean inRoom(long userId) {
    return userRoom.containsKey(userId);
  }

  /** GROUP_CALL_JOIN → GROUP_CALL_STATE (phản hồi) + đẩy GROUP_CALL_STATE cho mọi thành viên online của hội thoại. */
  public Packet join(ClientSession s, Packet p) {
    JoinReq r = ChatService.body(p, JoinReq.class);
    if (r.conversationId() == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    if (r.udpPort() == null || r.udpPort() < 1 || r.udpPort() > 65_535) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Cổng UDP không hợp lệ");
    long conv = r.conversationId();
    long me = s.getUserId();
    Set<Long> members = groups.members(conv);
    if (!members.contains(me)) throw ChatService.err(ErrorCode.ERR_CHAT_001, null);
    CallSignalingService c = calls;
    if (c != null && c.inCall(me)) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Bạn đang trong một cuộc gọi khác");
    Participant self = new Participant(me, chat.profile(me).displayName(), s.remoteIp(), r.udpPort());
    State st;
    synchronized (this) {
      Long other = userRoom.get(me);
      if (other != null && other != conv) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Bạn đang ở cuộc gọi nhóm khác");
      Map<Long, Participant> room = rooms.computeIfAbsent(conv, k -> new LinkedHashMap<>());
      if (!room.containsKey(me) && room.size() >= MAX_PARTICIPANTS) {
        throw ChatService.err(ErrorCode.ERR_CHAT_002, "Cuộc gọi nhóm đã đủ " + MAX_PARTICIPANTS + " người");
      }
      room.put(me, self); // vào lại (đổi cổng) thì ghi đè
      userRoom.put(me, conv);
      st = snapshot(conv);
    }
    broadcast(members, me, st);
    return Packet.of(p.requestId(), PacketType.GROUP_CALL_STATE, st);
  }

  /** GROUP_CALL_LEAVE: idempotent; phản hồi GROUP_CALL_STATE mới nhất của phòng. */
  public Packet leave(ClientSession s, Packet p) {
    Long conv = ChatService.body(p, ConvReq.class).conversationId();
    if (conv == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    State st = remove(s.getUserId(), conv);
    return Packet.of(p.requestId(), PacketType.GROUP_CALL_STATE, st != null ? st : snapshotLocked(conv));
  }

  /** Phiên của người dùng đóng: rời phòng và báo cho những người còn lại. */
  public void onDisconnect(ClientSession closed) {
    long uid = closed.getUserId();
    ClientSession current = sessions.get(uid);
    if (current != null && current != closed) return;
    Long conv = userRoom.get(uid);
    if (conv != null) remove(uid, conv);
  }

  /** @return trạng thái mới đã được phát cho cả hội thoại, null nếu user không ở phòng đó. */
  private State remove(long uid, long conv) {
    State st;
    synchronized (this) {
      Map<Long, Participant> room = rooms.get(conv);
      if (room == null || room.remove(uid) == null) return null;
      userRoom.remove(uid, conv);
      if (room.isEmpty()) rooms.remove(conv);
      st = snapshot(conv);
    }
    broadcast(groups.members(conv), uid, st);
    return st;
  }

  private synchronized State snapshotLocked(long conv) {
    return snapshot(conv);
  }

  /** Gọi khi đang giữ khóa this. */
  private State snapshot(long conv) {
    Map<Long, Participant> room = rooms.get(conv);
    return new State(conv, room == null ? List.of() : new ArrayList<>(room.values()));
  }

  private void broadcast(Set<Long> members, long except, State st) {
    Packet pkt = Packet.of(null, PacketType.GROUP_CALL_STATE, st);
    for (long id : members) {
      if (id == except) continue;
      ClientSession cs = sessions.get(id);
      if (cs != null) cs.send(pkt);
    }
  }
}
