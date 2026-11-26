package com.zalochat.server.service;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.dao.FriendDAO;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.shared.model.UserProfileDTO;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.TimeUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kết bạn (Phiên 1): tìm theo Gmail/username, gửi - chấp nhận - từ chối/hủy - xóa bạn, danh sách bạn + lời mời chờ.
 * Zero-Trust: "tôi" luôn là session.getUserId(). Mọi thay đổi quan hệ đẩy FRIEND_STATUS_UPDATED cho CẢ HAI phía (người kia chỉ nhận nếu online).
 */
public final class FriendService {

  public record SearchReq(String keyword) {}
  public record TargetReq(Long targetUserId) {}
  public record RespondReq(Long targetUserId, String action) {}

  public record Hit(long userId, String username, String displayName, String avatarUrl, String status, Long lastSeenAt, String relation) {}
  /** Quan hệ giữa người nhận gói và {@code userId} (hồ sơ của người kia kèm theo để client không cần hỏi lại). */
  public record StatusUpdated(long userId, String username, String displayName, String avatarUrl, String relation) {}
  public record Incoming(long userId, String username, String displayName, String avatarUrl, long createdAt) {}
  public record FriendView(long userId, String username, String email, String displayName, String avatarUrl, String status, Long lastSeenAt) {}
  public record PendingView(long userId, String username, String displayName, String avatarUrl, String direction, long createdAt) {}
  public record FriendList(List<FriendView> friends, List<PendingView> pending) {}

  private static final int MAX_KEYWORD = 100;
  private static final int SEARCH_LIMIT = 20;

  private final DbPool pool;
  private final UserDAO userDao;
  private final FriendDAO friendDao = new FriendDAO();
  private final ChatService chat;
  private final ConcurrentHashMap<Long, ClientSession> sessions;

  public FriendService(DbPool pool, UserDAO userDao, ChatService chat, ConcurrentHashMap<Long, ClientSession> sessions) {
    this.pool = pool;
    this.userDao = userDao;
    this.chat = chat;
    this.sessions = sessions;
  }

  private String presence(long userId) {
    return sessions.containsKey(userId) ? "ONLINE" : "OFFLINE";
  }

  // ------------------------------------------------------- USER_SEARCH_REQUEST

  public Packet search(ClientSession s, Packet p) {
    String kw = ChatService.body(p, SearchReq.class).keyword();
    kw = kw == null ? "" : kw.trim();
    if (kw.codePointCount(0, kw.length()) > MAX_KEYWORD) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Từ khóa tối đa " + MAX_KEYWORD + " ký tự");
    List<Hit> hits = new ArrayList<>();
    if (!kw.isEmpty()) {
      String key = kw;
      for (UserDAO.FriendHit h : chat.read(c -> userDao.searchForFriends(c, s.getUserId(), key, SEARCH_LIMIT))) {
        hits.add(new Hit(h.userId(), h.username(), h.displayName(), h.avatarUrl(), presence(h.userId()), h.lastSeenAt(), h.relation()));
      }
    }
    return Packet.of(p.requestId(), PacketType.USER_SEARCH_RESULT, Map.of("users", hits));
  }

  // ------------------------------------------------------ FRIEND_REQUEST_SEND

  private record SendOutcome(String relation, boolean created, boolean accepted) {}

  public Packet send(ClientSession s, Packet p) {
    long me = s.getUserId();
    long target = requireTarget(ChatService.body(p, TargetReq.class).targetUserId(), me);
    SendOutcome out =
        chat.tx(
            c -> {
              if (userDao.findProfile(c, target).isEmpty()) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Người dùng không tồn tại");
              long now = TimeUtil.nowMs();
              if (friendDao.insertPending(c, me, target, now)) return new SendOutcome("PENDING_SENT", true, false);
              FriendDAO.Row row = friendDao.lock(c, me, target).orElseThrow(() -> ChatService.err(ErrorCode.ERR_SYS_500, null));
              if ("ACCEPTED".equals(row.status())) return new SendOutcome("ACCEPTED", false, false);
              if (row.requesterId() == me) return new SendOutcome("PENDING_SENT", false, false); // gửi lại: idempotent
              friendDao.accept(c, me, target, now); // đối phương đã mời mình trước → ghép đôi luôn
              return new SendOutcome("ACCEPTED", false, true);
            });
    if (out.created()) {
      UserProfileDTO mine = chat.profile(me);
      push(target, Packet.of(null, PacketType.FRIEND_REQUEST_INCOMING, new Incoming(me, mine.username(), mine.displayName(), mine.avatarUrl(), TimeUtil.nowMs())));
    } else if (out.accepted()) {
      push(target, statusPacket(null, me, "ACCEPTED"));
    }
    return statusPacket(p.requestId(), target, out.relation());
  }

  // ---------------------------------------------------- FRIEND_REQUEST_RESPOND

  public Packet respond(ClientSession s, Packet p) {
    long me = s.getUserId();
    RespondReq r = ChatService.body(p, RespondReq.class);
    long target = requireTarget(r.targetUserId(), me);
    boolean accept = "ACCEPT".equals(r.action());
    if (!accept && !"REJECT".equals(r.action())) throw ChatService.err(ErrorCode.ERR_CHAT_002, "action phải là ACCEPT hoặc REJECT");
    String relation =
        chat.tx(
            c -> {
              FriendDAO.Row row = friendDao.lock(c, me, target).orElseThrow(() -> ChatService.err(ErrorCode.ERR_CHAT_003, "Không có lời mời kết bạn"));
              if ("ACCEPTED".equals(row.status())) {
                if (accept) return "ACCEPTED"; // idempotent
                throw ChatService.err(ErrorCode.ERR_CHAT_003, "Hai bạn đã là bạn bè, hãy dùng FRIEND_REMOVE để hủy");
              }
              if (accept) {
                if (row.requesterId() == me) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Bạn không thể tự chấp nhận lời mời do chính mình gửi");
                friendDao.accept(c, me, target, TimeUtil.nowMs());
                return "ACCEPTED";
              }
              friendDao.delete(c, me, target); // người nhận từ chối hoặc người gửi hủy lời mời
              return "NONE";
            });
    push(target, statusPacket(null, me, relation));
    return statusPacket(p.requestId(), target, relation);
  }

  // ------------------------------------------------------------ FRIEND_REMOVE

  public Packet remove(ClientSession s, Packet p) {
    long me = s.getUserId();
    long target = requireTarget(ChatService.body(p, TargetReq.class).targetUserId(), me);
    chat.tx(
        c -> {
          FriendDAO.Row row = friendDao.lock(c, me, target).orElse(null);
          if (row == null || !"ACCEPTED".equals(row.status())) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Hai bạn chưa là bạn bè");
          friendDao.delete(c, me, target);
          return null;
        });
    push(target, statusPacket(null, me, "NONE"));
    return statusPacket(p.requestId(), target, "NONE");
  }

  // --------------------------------------------------------- FRIEND_LIST_FETCH

  public Packet list(ClientSession s, Packet p) {
    long me = s.getUserId();
    FriendList out =
        chat.read(
            c -> {
              List<FriendView> friends = new ArrayList<>();
              for (FriendDAO.Person f : friendDao.friends(c, me)) {
                friends.add(new FriendView(f.userId(), f.username(), f.email(), f.displayName(), f.avatarUrl(), presence(f.userId()), f.lastSeenAt()));
              }
              List<PendingView> pending = new ArrayList<>();
              for (FriendDAO.Pending q : friendDao.pending(c, me)) {
                FriendDAO.Person f = q.person();
                pending.add(new PendingView(f.userId(), f.username(), f.displayName(), f.avatarUrl(), q.requesterId() == me ? "OUTGOING" : "INCOMING", q.createdAt()));
              }
              return new FriendList(friends, pending);
            });
    return Packet.of(p.requestId(), PacketType.FRIEND_LIST_RESULT, out);
  }

  // ------------------------------------------------------------------ helpers

  private static long requireTarget(Long target, long me) {
    if (target == null || target == me) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Người dùng không hợp lệ");
    return target;
  }

  /** Gói "quan hệ của bạn với {@code about} là {@code relation}" (hồ sơ {@code about} lấy từ cache). */
  private Packet statusPacket(String requestId, long about, String relation) {
    UserProfileDTO u = chat.profile(about);
    return Packet.of(requestId, PacketType.FRIEND_STATUS_UPDATED, new StatusUpdated(about, u.username(), u.displayName(), u.avatarUrl(), relation));
  }

  private void push(long userId, Packet pkt) {
    ClientSession cs = sessions.get(userId);
    if (cs != null) cs.send(pkt);
  }
}
