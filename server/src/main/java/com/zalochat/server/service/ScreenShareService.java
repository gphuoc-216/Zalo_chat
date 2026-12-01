package com.zalochat.server.service;

import com.zalochat.server.network.ClientSession;
import com.zalochat.server.service.AuthService.AuthException;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Chia sẻ màn hình: mỗi hội thoại tối đa {@link #MAX_SHARERS} người phát cùng lúc (phòng họp), mỗi người chỉ phát ở 1 hội thoại. Báo hiệu (START/STOP/STATE) đi Port 5000; khung hình JPEG đi Port 5001
 * (OpCode 0x04 push / 0x05 subscribe) và được relay theo "latest-frame-wins": mỗi người xem có hàng đợi 2 khung, đầy thì bỏ khung cũ nhất.
 */
public final class ScreenShareService {

  public record ConvReq(Long conversationId) {}
  public record State(long conversationId, boolean sharing, Long sharerId, String sharerName) {}

  /** Người xem: hàng đợi tối đa 2 khung; người xem chậm không bao giờ làm chậm người phát hay người xem khác. */
  public static final class Subscriber implements Closeable {
    public static final byte[] END = new byte[0];
    // [ÔN TẬP] Mỗi người xem chỉ giữ tối đa 2 khung
    static final int CAPACITY = 2;

    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(CAPACITY);
    private volatile boolean closed;

    /** Thêm khung mới nhất; nếu đầy thì bỏ khung cũ nhất. */
    public void offer(byte[] frame) {
      if (closed) return;
      // [ÔN TẬP] Đầy -> bỏ khung CŨ NHẤT rồi thêm khung mới (latest-frame-wins); người phát không bao giờ phải chờ
      while (!queue.offer(frame)) queue.poll();
    }

    /** @return khung kế tiếp, {@link #END} khi phiên kết thúc, null nếu hết {@code timeoutMs} mà chưa có gì. */
    public byte[] next(long timeoutMs) throws InterruptedException {
      // [ÔN TẬP] Người xem lấy khung, chờ tối đa timeoutMs
      return queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
      closed = true;
      queue.clear();
      // [ÔN TẬP] Đóng: đẩy dấu END để luồng gửi biết phiên đã hết
      queue.offer(END);
    }

    public int queued() {
      return queue.size();
    }
  }

  /** Một phiên trình chiếu đang diễn ra. */
  public static final class Share {
    final long conversationId;
    final long sharerId;
    final String sharerName;
    final List<Subscriber> subscribers = new CopyOnWriteArrayList<>();
    volatile boolean pusherAttached;
    volatile Closeable pusherConnection;

    Share(long conversationId, long sharerId, String sharerName) {
      this.conversationId = conversationId;
      this.sharerId = sharerId;
      this.sharerName = sharerName;
    }

    public void setPusherConnection(Closeable c) {
      pusherConnection = c;
    }
  }

  private final ChatService chat;
  private final GroupService groups;
  private final Map<Long, ClientSession> sessions;
  /** Khóa phiên: (hội thoại, người phát). */
  private record Key(long conv, long sharer) {}

  // [ÔN TẬP] Tối đa 4 người cùng chia sẻ trong 1 hội thoại
  public static final int MAX_SHARERS = 4;

  private final Map<Key, Share> shares = new ConcurrentHashMap<>();

  public ScreenShareService(ChatService chat, GroupService groups, Map<Long, ClientSession> sessions) {
    this.chat = chat;
    this.groups = groups;
    this.sessions = sessions;
  }

  // -------------------------------------------------------- Port 5000 (báo hiệu)

  public Packet start(ClientSession s, Packet p) {
    long conv = requireConv(p);
    long me = s.getUserId();
    Set<Long> members = requireMember(conv, me);
    String name = chat.profile(me).displayName();
    Share created = new Share(conv, me, name);
    synchronized (this) {
      Share cur = shares.get(new Key(conv, me));
      // [ÔN TẬP] Bấm 2 lần không tạo 2 phiên
      if (cur != null) return statePacket(p.requestId(), cur); // idempotent
      int inConv = 0;
      for (Share other : shares.values()) {
        // [ÔN TẬP] Mỗi người chỉ chia sẻ ở 1 hội thoại
        if (other.sharerId == me) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Bạn đang chia sẻ màn hình ở một hội thoại khác");
        if (other.conversationId == conv) inConv++;
      }
      if (inConv >= MAX_SHARERS) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Đã có " + MAX_SHARERS + " người đang chia sẻ màn hình trong hội thoại này");
      // [ÔN TẬP] Ghi nhận phiên mới
      shares.put(new Key(conv, me), created);
    }
    // [ÔN TẬP] Báo thành viên khác: SCREEN_SHARE_STATE{sharing:true}
    broadcast(members, me, created);
    return statePacket(p.requestId(), created);
  }

  public Packet stop(ClientSession s, Packet p) {
    long conv = requireConv(p);
    Share cur = shares.get(new Key(conv, s.getUserId())); // chỉ dừng được phiên của chính mình
    if (cur == null) return Packet.of(p.requestId(), PacketType.SCREEN_SHARE_STATE, new State(conv, false, null, null)); // idempotent
    stopShare(cur);
    return Packet.of(p.requestId(), PacketType.SCREEN_SHARE_STATE, new State(conv, false, null, null));
  }

  /** Phiên điều khiển của người dùng đóng: dừng mọi phiên họ đang phát. */
  public void onDisconnect(ClientSession closed) {
    long uid = closed.getUserId();
    ClientSession current = sessions.get(uid);
    if (current != null && current != closed) return;
    for (Share sh : shares.values()) if (sh.sharerId == uid) stopShare(sh);
  }

  // ---------------------------------------------- Port 5001 (khung hình, do BinaryMediaServer gọi)

  /** Người phát mở kênh đẩy khung hình. @throws AuthException ERR_CHAT_001 nếu không phải người đang phát; ERR_CHAT_002 nếu đã có kênh đẩy. */
  public Share attachPusher(long userId, long conv) {
    Share sh = shares.get(new Key(conv, userId));
    if (sh == null) throw ChatService.err(ErrorCode.ERR_CHAT_001, "Bạn không phải người đang chia sẻ màn hình của hội thoại này");
    synchronized (sh) {
      // [ÔN TẬP] Mỗi phiên chỉ được 1 kênh đẩy khung
      if (sh.pusherAttached) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Đã có kênh đẩy khung hình");
      sh.pusherAttached = true;
    }
    return sh;
  }

  public void relay(Share sh, byte[] frame) {
    // [ÔN TẬP] Phát lại khung cho từng người xem (không chặn)
    for (Subscriber sub : sh.subscribers) sub.offer(frame);
  }

  /** Kênh đẩy bị đứt/đóng: nếu phiên đó vẫn là phiên hiện tại thì dừng và báo cả hội thoại. */
  public void pusherEnded(Share sh) {
    stopShare(sh);
  }

  /**
   * Xem màn hình của {@code sharerId} (null = người phát bất kỳ trong hội thoại, tương thích client cũ).
   * @throws AuthException ERR_CHAT_001 không phải thành viên; ERR_CHAT_003 người đó không chia sẻ.
   */
  public Share subscribeTarget(long userId, long conv, Long sharerId) {
    requireMember(conv, userId);
    Share sh = sharerId != null ? shares.get(new Key(conv, sharerId))
        : shares.values().stream().filter(x -> x.conversationId == conv).findFirst().orElse(null);
    if (sh == null) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Hiện không có ai chia sẻ màn hình này");
    return sh;
  }

  public Subscriber subscribe(Share sh) {
    Subscriber sub = new Subscriber();
    sh.subscribers.add(sub);
    // [ÔN TẬP] Kiểm lại: phiên có vừa dừng đúng lúc đăng ký không
    if (shares.get(new Key(sh.conversationId, sh.sharerId)) != sh) { // phiên vừa dừng đúng lúc đăng ký
      sh.subscribers.remove(sub);
      throw ChatService.err(ErrorCode.ERR_CHAT_003, "Phiên chia sẻ vừa kết thúc");
    }
    return sub;
  }

  public void unsubscribe(Share sh, Subscriber sub) {
    sh.subscribers.remove(sub);
  }

  // --------------------------------------------------------------------- helpers

  private void stopShare(Share sh) {
    // [ÔN TẬP] Chỉ dừng 1 lần
    if (!shares.remove(new Key(sh.conversationId, sh.sharerId), sh)) return;
    // [ÔN TẬP] Báo mọi người xem: hết phiên
    for (Subscriber sub : sh.subscribers) sub.close();
    Closeable c = sh.pusherConnection;
    if (c != null) {
      try {
        c.close();
      } catch (IOException ignored) {
        // đang đóng; không còn việc gì để làm
      }
    }
    // [ÔN TẬP] Báo cả hội thoại: sharing:false
    State off = new State(sh.conversationId, false, sh.sharerId, sh.sharerName);
    Packet pkt = Packet.of(null, PacketType.SCREEN_SHARE_STATE, off);
    for (long id : groups.members(sh.conversationId)) {
      ClientSession cs = sessions.get(id);
      if (cs != null) cs.send(pkt);
    }
  }

  private void broadcast(Set<Long> members, long exceptUser, Share sh) {
    Packet pkt = statePacket(null, sh);
    for (long id : members) {
      if (id == exceptUser) continue;
      ClientSession cs = sessions.get(id);
      if (cs != null) cs.send(pkt);
    }
  }

  private static Packet statePacket(String requestId, Share sh) {
    return Packet.of(requestId, PacketType.SCREEN_SHARE_STATE, new State(sh.conversationId, true, sh.sharerId, sh.sharerName));
  }

  private static long requireConv(Packet p) {
    Long conv = ChatService.body(p, ConvReq.class).conversationId();
    if (conv == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    return conv;
  }

  private Set<Long> requireMember(long conv, long userId) {
    Set<Long> members = groups.members(conv);
    if (!members.contains(userId)) throw ChatService.err(ErrorCode.ERR_CHAT_001, null);
    return members;
  }
}
