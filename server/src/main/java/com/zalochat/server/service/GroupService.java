package com.zalochat.server.service;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.dao.ConversationDAO;
import com.zalochat.server.dao.MessageDAO;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.server.service.ChatService.MemberView;
import com.zalochat.shared.model.UserProfileDTO;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.TimeUtil;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** F03: nhóm TCP — tạo/thêm/xóa/rời, phân quyền OWNER/ADMIN/MEMBER, gửi tin nhóm với fan-out bất đồng bộ. */
public final class GroupService implements AutoCloseable {

  public record CreateReq(String name, List<Long> memberIds) {}
  public record MemberReq(Long conversationId, Long targetUserId) {}
  public record LeaveReq(Long conversationId) {}
  public record SendReq(String clientMsgId, Long conversationId, String msgType, String content, String attachmentId) {}
  public record GroupCreated(long conversationId, String name, long ownerId, List<MemberView> members) {}
  public record MemberUpdated(long conversationId, String action, long targetUserId, Long newOwnerId) {}

  /** Kết quả GROUP_LEAVE: thành viên còn lại và chủ nhóm mới (null nếu không đổi). */
  private record LeaveOutcome(Set<Long> remaining, Long newOwner) {}

  private static final Logger log = LoggerFactory.getLogger(GroupService.class);

  private final DbPool pool;
  private final UserDAO userDao;
  private final ChatService chat;
  private final Map<Long, ClientSession> sessions;
  private final ConversationDAO convDao = new ConversationDAO();
  private final MessageDAO msgDao = new MessageDAO();
  /** conversationId → thành viên (cả P2P lẫn nhóm); miss thì đọc MySQL. Giá trị bất biến, thay nguyên khối khi đổi. */
  private final ConcurrentHashMap<Long, Set<Long>> groupMembersCache = new ConcurrentHashMap<>();
  private final ExecutorService broadcastExecutor =
      Executors.newFixedThreadPool(
          16,
          r -> {
            Thread t = new Thread(r, "group-broadcast");
            t.setDaemon(true);
            return t;
          });

  public GroupService(DbPool pool, UserDAO userDao, ChatService chat, Map<Long, ClientSession> sessions) {
    this.pool = pool;
    this.userDao = userDao;
    this.chat = chat;
    this.sessions = sessions;
  }

  // ------------------------------------------------------- members cache

  public Set<Long> members(long convId) {
    Set<Long> cached = groupMembersCache.get(convId);
    if (cached != null) return cached;
    Set<Long> loaded = Set.copyOf(chat.read(c -> convDao.memberIds(c, convId)));
    if (loaded.isEmpty()) return loaded;
    Set<Long> prev = groupMembersCache.putIfAbsent(convId, loaded);
    return prev != null ? prev : loaded;
  }

  void remember(long convId, Collection<Long> memberIds) {
    groupMembersCache.put(convId, Set.copyOf(memberIds));
  }

  // --------------------------------------------------------------- CREATE

  public Packet create(ClientSession s, Packet p) {
    CreateReq r = ChatService.body(p, CreateReq.class);
    String name = r.name() == null ? "" : r.name().trim();
    if (name.isEmpty() || name.codePointCount(0, name.length()) > 100) {
      throw ChatService.err(ErrorCode.ERR_CHAT_002, "Tên nhóm phải từ 1-100 ký tự");
    }
    long me = s.getUserId();
    Set<Long> others = new LinkedHashSet<>(r.memberIds() == null ? List.<Long>of() : r.memberIds());
    others.remove(null);
    others.remove(me);
    if (others.size() < 2) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Nhóm cần ít nhất 3 người (bạn và 2 người khác)");

    String systemText = chat.profile(me).displayName() + " đã tạo nhóm";
    long convId =
        chat.tx(
            c -> {
              for (long id : others) {
                if (userDao.findProfile(c, id).isEmpty()) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Thành viên không tồn tại");
              }
              long now = TimeUtil.nowMs();
              long id = convDao.insertGroup(c, name, me, now);
              convDao.addMember(c, id, me, "OWNER", now);
              for (long uid : others) convDao.addMember(c, id, uid, "MEMBER", now);
              msgDao.insert(c, UUID.randomUUID().toString(), id, me, "SYSTEM", systemText, now);
              return id;
            });
    Set<Long> all = new LinkedHashSet<>();
    all.add(me);
    all.addAll(others);
    remember(convId, all);

    List<MemberView> views = new ArrayList<>();
    for (long uid : all) {
      UserProfileDTO u = chat.profile(uid);
      views.add(new MemberView(uid, u.username(), u.displayName(), u.avatarUrl(), uid == me ? "OWNER" : "MEMBER", null, null));
    }
    GroupCreated payload = new GroupCreated(convId, name, me, views);
    fanOut(all, me, Packet.of(null, PacketType.GROUP_CREATED, payload));
    return Packet.of(p.requestId(), PacketType.GROUP_CREATED, payload);
  }

  // ------------------------------------------------------ ADD / REMOVE / LEAVE

  public Packet addMember(ClientSession s, Packet p) {
    MemberReq r = memberReq(p);
    long me = s.getUserId();
    long convId = r.conversationId();
    long target = r.targetUserId();
    Set<Long> after =
        chat.tx(
            c -> {
              requireGroup(c, convId);
              requireManager(c, convId, me);
              if (userDao.findProfile(c, target).isEmpty()) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Người dùng không tồn tại");
              if (convDao.roleOf(c, convId, target).isPresent()) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Người dùng đã ở trong nhóm");
              convDao.addMember(c, convId, target, "MEMBER", TimeUtil.nowMs());
              return convDao.memberIds(c, convId);
            });
    remember(convId, after);
    MemberUpdated u = new MemberUpdated(convId, "ADD", target, null);
    fanOut(after, me, Packet.of(null, PacketType.GROUP_MEMBER_UPDATED, u));
    return Packet.of(p.requestId(), PacketType.GROUP_MEMBER_UPDATED, u);
  }

  public Packet removeMember(ClientSession s, Packet p) {
    MemberReq r = memberReq(p);
    long me = s.getUserId();
    long convId = r.conversationId();
    long target = r.targetUserId();
    if (target == me) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Muốn tự rời nhóm hãy dùng GROUP_LEAVE");
    Set<Long> before =
        chat.tx(
            c -> {
              requireGroup(c, convId);
              String myRole = requireManager(c, convId, me);
              String targetRole = convDao.roleOf(c, convId, target).orElseThrow(() -> ChatService.err(ErrorCode.ERR_CHAT_003, "Người này không ở trong nhóm"));
              if (targetRole.equals("OWNER") || (targetRole.equals("ADMIN") && !myRole.equals("OWNER"))) {
                throw ChatService.err(ErrorCode.ERR_CHAT_001, "Bạn không đủ quyền xóa thành viên này");
              }
              Set<Long> members = convDao.memberIds(c, convId);
              convDao.removeMember(c, convId, target);
              return members;
            });
    Set<Long> after = new LinkedHashSet<>(before);
    after.remove(target);
    remember(convId, after);
    MemberUpdated u = new MemberUpdated(convId, "REMOVE", target, null);
    fanOut(before, me, Packet.of(null, PacketType.GROUP_MEMBER_UPDATED, u)); // gồm cả người bị xóa để client ẩn phòng
    return Packet.of(p.requestId(), PacketType.GROUP_MEMBER_UPDATED, u);
  }

  public Packet leave(ClientSession s, Packet p) {
    LeaveReq r = ChatService.body(p, LeaveReq.class);
    if (r.conversationId() == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    long me = s.getUserId();
    long convId = r.conversationId();
    LeaveOutcome out =
        chat.tx(
            c -> {
              requireGroup(c, convId);
              String role = convDao.roleOf(c, convId, me).orElseThrow(() -> ChatService.err(ErrorCode.ERR_CHAT_001, null));
              convDao.removeMember(c, convId, me);
              Set<Long> remaining = convDao.memberIds(c, convId);
              if (remaining.isEmpty()) {
                convDao.delete(c, convId); // không còn ai → xóa nhóm
                return new LeaveOutcome(remaining, null);
              }
              Long newOwner = null;
              if (role.equals("OWNER")) {
                newOwner = convDao.oldestMember(c, convId).orElseThrow();
                convDao.transferOwnership(c, convId, newOwner);
              }
              return new LeaveOutcome(remaining, newOwner);
            });
    if (out.remaining().isEmpty()) {
      groupMembersCache.remove(convId);
    } else {
      remember(convId, out.remaining());
      fanOut(out.remaining(), me, Packet.of(null, PacketType.GROUP_MEMBER_UPDATED, new MemberUpdated(convId, "LEAVE", me, null)));
      if (out.newOwner() != null) {
        MemberUpdated changed = new MemberUpdated(convId, "OWNER_CHANGED", out.newOwner(), out.newOwner());
        fanOut(out.remaining(), me, Packet.of(null, PacketType.GROUP_MEMBER_UPDATED, changed));
      }
    }
    return Packet.of(p.requestId(), PacketType.GROUP_MEMBER_UPDATED, new MemberUpdated(convId, "LEAVE", me, out.newOwner()));
  }

  private static MemberReq memberReq(Packet p) {
    MemberReq r = ChatService.body(p, MemberReq.class);
    if (r.conversationId() == null || r.targetUserId() == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId hoặc targetUserId");
    return r;
  }

  /** Khóa dòng nhóm; không phải nhóm/không tồn tại → ERR_CHAT_003. */
  private void requireGroup(java.sql.Connection c, long convId) throws SQLException {
    if (!convDao.lockGroup(c, convId)) throw ChatService.err(ErrorCode.ERR_CHAT_003, "Nhóm không tồn tại");
  }

  /** @return role của người thao tác (OWNER hoặc ADMIN); ngược lại ERR_CHAT_001. */
  private String requireManager(java.sql.Connection c, long convId, long userId) throws SQLException {
    String role = convDao.roleOf(c, convId, userId).orElse(null);
    if (role == null || role.equals("MEMBER")) throw ChatService.err(ErrorCode.ERR_CHAT_001, null);
    return role;
  }

  // ------------------------------------------------------------ GROUP_MSG_SEND

  public Packet send(ClientSession s, Packet p) {
    SendReq r = ChatService.body(p, SendReq.class);
    ChatService.warnSpoofedSender(s, p);
    String clientMsgId = ChatService.requireClientMsgId(r.clientMsgId());
    String content = ChatService.requireText(r.msgType(), r.content(), r.attachmentId());
    if (r.conversationId() == null) throw ChatService.err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    long me = s.getUserId();
    long convId = r.conversationId();
    Set<Long> members = members(convId);
    if (!members.contains(me)) throw ChatService.err(ErrorCode.ERR_CHAT_001, null);

    List<Long> recipients = members.stream().filter(id -> id != me).toList();
    ChatService.Stored st = chat.store(convId, me, clientMsgId, r.msgType(), content, r.attachmentId(), recipients);
    s.send(Packet.of(p.requestId(), PacketType.MSG_ACK, st.ack())); // ACK trước, rồi mới fan-out (xem ChatService.sendP2p)
    if (!st.duplicate()) fanOut(members, me, Packet.of(null, PacketType.GROUP_MSG_RECEIVE, st.view()));
    return null;
  }

  /** Chụp snapshot các session đang online rồi giao song song; 1 client lỗi/chậm không ảnh hưởng các client khác. */
  private void fanOut(Collection<Long> memberIds, long exceptUserId, Packet pkt) {
    List<ClientSession> snapshot = memberIds.stream().filter(id -> id != exceptUserId).map(sessions::get).filter(Objects::nonNull).toList();
    for (ClientSession cs : snapshot) {
      try {
        broadcastExecutor.execute(() -> deliver(cs, pkt));
      } catch (RejectedExecutionException e) {
        log.debug("broadcast executor đã đóng");
        return;
      }
    }
  }

  private static void deliver(ClientSession cs, Packet pkt) {
    try {
      cs.send(pkt);
    } catch (RuntimeException e) {
      log.warn("Giao gói cho {} lỗi: {}", cs.remoteAddress(), e.toString());
      cs.close();
    }
  }

  @Override
  public void close() {
    broadcastExecutor.shutdownNow();
  }
}
