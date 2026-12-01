package com.zalochat.server.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.zalochat.server.config.DbPool;
import com.zalochat.server.dao.AttachmentDAO;
import com.zalochat.server.dao.ConversationDAO;
import com.zalochat.server.dao.MessageDAO;
import com.zalochat.server.dao.ReceiptDAO;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.server.service.AuthService.AuthException;
import com.zalochat.shared.model.Attachment;
import com.zalochat.shared.model.User;
import com.zalochat.shared.model.UserProfileDTO;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.JsonUtil;
import com.zalochat.shared.util.MagicBytesUtil;
import com.zalochat.shared.util.TimeUtil;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * F02 (P2P TCP), F05 (Emoji/Reaction), F06 (lịch sử, tìm kiếm), F11 (giờ server), F12 (người gửi + hồ sơ).
 * Zero-Trust: senderId LUÔN là session.getUserId(); mọi mốc thời gian do server sinh.
 */
public final class ChatService {

  // ---- request payloads (nhận từ client) ----
  public record UserSearchReq(String keyword) {}
  public record P2pSendReq(String clientMsgId, Long receiverId, String msgType, String content, String attachmentId) {}
  public record ReactionReq(Long conversationId, Long messageId, String emojiCode) {}
  public record HistoryFetchReq(Long conversationId, Long beforeMessageId, Integer limit) {}
  public record HistorySearchReq(Long conversationId, String keyword, Integer limit) {}
  public record ProfileUpdateReq(String displayName, String avatarAttachmentId) {}
  public record ConvRef(Long conversationId) {}
  public record ReceiptReq(Long conversationId, Long messageId, Long lastReadMessageId) {}

  // ---- response payloads (gửi cho client) ----
  public record Ack(String clientMsgId, long messageId, long conversationId, long serverTimeMs, String state) {}
  public record AttachmentView(
      String attachmentId, String originalName, String mimeType, long fileSizeBytes, String sha256,
      boolean hasThumbnail, Integer durationMs, Integer width, Integer height) {}
  /** Khung tin nhắn dùng chung cho *_MSG_RECEIVE, HISTORY_RESULT.messages và CONV_LIST_RESULT.lastMessage. */
  public record MessageView(
      long messageId, long conversationId, UserProfileDTO sender, String msgType, String content, AttachmentView attachment,
      long serverTimeMs,
      @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Integer> reactions,
      @JsonInclude(JsonInclude.Include.NON_NULL) List<String> myReactions,
      /** Trạng thái tổng hợp SENT/DELIVERED/READ — chỉ có ở tin do chính người đang xem gửi (HISTORY/CONV_LIST). */
      @JsonInclude(JsonInclude.Include.NON_NULL) String state) {}
  public record MemberView(
      long userId, String username, String displayName, String avatarUrl, String role,
      @JsonInclude(JsonInclude.Include.NON_NULL) String status,
      @JsonInclude(JsonInclude.Include.NON_NULL) Long lastSeenAt) {}
  public record ConvView(
      long conversationId, String type, String name, long unreadCount, long updatedAt, MessageView lastMessage, List<MemberView> members) {}
  public record UserHit(long userId, String username, String displayName, String avatarUrl, String status, Long lastSeenAt) {}
  public record ReactionUpdated(long conversationId, long messageId, long userId, String emojiCode, String action, Map<String, Integer> summary) {}
  public record ProfileUpdated(long userId, String displayName, String avatarUrl) {}
  public record TypingIndicator(long conversationId, long userId, String displayName, @JsonProperty("isTyping") boolean isTyping) {}
  public record StateUpdated(long conversationId, long upToMessageId, long readerId, String state, long updatedAt) {}
  public record SearchHitView(long messageId, long conversationId, String snippet, long serverTimeMs) {}

  /** Kết quả lưu tin; duplicate = true khi client gửi lại cùng clientMsgId (không đẩy lại cho người nhận). */
  public record Stored(Ack ack, MessageView view, boolean duplicate) {}

  private static final Logger log = LoggerFactory.getLogger(ChatService.class);
  static final int MAX_CONTENT_CHARS = 4000;
  private static final int DEFAULT_HISTORY_LIMIT = 30;
  private static final int MAX_HISTORY_LIMIT = 50;
  private static final int DEFAULT_SEARCH_LIMIT = 20;
  private static final int SNIPPET_CHARS = 120;

  /** Whitelist reaction (docs/API-CONTRACTS §1.2.C). Khóa = emoji đã bỏ U+FE0F để "❤" và "❤️" đều được chấp nhận. */
  private static final Map<String, String> REACTIONS =
      Map.of(
          "👍", "👍",
          "❤", "❤️", // khóa không có U+FE0F, giá trị chuẩn có U+FE0F
          "😂", "😂",
          "😮", "😮",
          "😢", "😢",
          "😡", "😡");
  private static final String VARIATION_SELECTOR = new String(Character.toChars(0xFE0F));

  private final DbPool pool;
  private final UserDAO userDao;
  private final ConversationDAO convDao = new ConversationDAO();
  private final MessageDAO msgDao = new MessageDAO();
  private final ReceiptDAO receiptDao = new ReceiptDAO();
  private final AttachmentDAO attDao = new AttachmentDAO();
  private final Map<Long, ClientSession> sessions;
  private final ConcurrentHashMap<Long, UserProfileDTO> userProfileCache = new ConcurrentHashMap<>();
  private volatile GroupService groups;

  public ChatService(DbPool pool, UserDAO userDao, Map<Long, ClientSession> sessions) {
    this.pool = pool;
    this.userDao = userDao;
    this.sessions = sessions;
  }

  /** Hai service tham chiếu lẫn nhau (cache thành viên nằm ở GroupService) nên gắn sau khi khởi tạo. */
  public void setGroups(GroupService groups) {
    this.groups = groups;
  }

  // ------------------------------------------------------------ USER_SEARCH

  public Packet userSearch(ClientSession s, Packet p) {
    UserSearchReq r = body(p, UserSearchReq.class);
    String kw = r.keyword() == null ? "" : r.keyword().trim();
    if (kw.codePointCount(0, kw.length()) > 50) throw err(ErrorCode.ERR_CHAT_002, "Từ khóa tối đa 50 ký tự");
    List<UserHit> hits = new ArrayList<>();
    if (!kw.isEmpty()) {
      for (User u : read(c -> userDao.search(c, s.getUserId(), kw, 20))) {
        hits.add(new UserHit(u.userId(), u.username(), u.displayName(), u.avatarUrl(), u.status().name(), u.lastSeenAt()));
      }
    }
    return Packet.of(p.requestId(), PacketType.USER_SEARCH_RESULT, Map.of("users", hits));
  }

  // ---------------------------------------------------------------- P2P

  public Packet sendP2p(ClientSession s, Packet p) {
    P2pSendReq r = body(p, P2pSendReq.class);
    warnSpoofedSender(s, p);
    String clientMsgId = requireClientMsgId(r.clientMsgId());
    String content = requireText(r.msgType(), r.content(), r.attachmentId());
    long me = s.getUserId();
    if (r.receiverId() == null || r.receiverId() == me) throw err(ErrorCode.ERR_CHAT_002, "Người nhận không hợp lệ");
    long peer = r.receiverId();
    if (read(c -> userDao.findProfile(c, peer)).isEmpty()) throw err(ErrorCode.ERR_CHAT_003, "Người nhận không tồn tại");

    long convId = read(c -> convDao.findOrCreateP2p(c, me, peer, TimeUtil.nowMs()));
    groups.remember(convId, Set.of(me, peer));
    Stored st = store(convId, me, clientMsgId, r.msgType(), content, r.attachmentId(), List.of(peer));
    // ACK vào hàng đợi của người gửi TRƯỚC khi đẩy cho người nhận: MSG_STATE_UPDATED (DELIVERED/READ) luôn đến sau MSG_ACK
    s.send(Packet.of(p.requestId(), PacketType.MSG_ACK, st.ack()));
    if (!st.duplicate()) {
      ClientSession receiver = sessions.get(peer);
      if (receiver != null) receiver.send(Packet.of(null, PacketType.P2P_MSG_RECEIVE, st.view())); // offline → đọc lại qua HISTORY/CONV_LIST
    }
    return null;
  }

  /**
   * Lưu tin (kèm gắn attachment nếu có) + receipts SENT + cập nhật conversations.updated_at trong 1 transaction. Idempotent theo UNIQUE(sender_id, client_msg_id):
   * gửi lại → trả MSG_ACK của tin cũ, không tạo bản ghi mới. serverTimeMs luôn do server sinh.
   */
  Stored store(long convId, long senderId, String clientMsgId, String msgType, String content, String attachmentId, Collection<Long> recipients) {
    Optional<MessageDAO.Existing> dup = read(c -> msgDao.findExisting(c, senderId, clientMsgId));
    if (dup.isPresent()) return duplicate(dup.get(), clientMsgId);
    long now = TimeUtil.nowMs();
    long id;
    AttachmentView att = null;
    try {
      Object[] saved =
          pool.tx(
              c -> {
                convDao.touch(c, convId, now); // khóa dòng hội thoại trước, rồi mới chèn tin
                Attachment a = null;
                if (attachmentId != null) { // tệp phải do CHÍNH người gửi tải lên, chưa gắn tin nào, đúng loại (không tin msgType của client)
                  a = attDao.findUnlinkedOwned(c, attachmentId, senderId).orElseThrow(() -> err(ErrorCode.ERR_MEDIA_004, "Tệp đính kèm không tồn tại hoặc đã được dùng"));
                  if (!MagicBytesUtil.msgTypeOfMime(a.mimeType()).equals(msgType)) throw err(ErrorCode.ERR_CHAT_002, "msgType không khớp loại tệp đính kèm");
                }
                long mid = msgDao.insert(c, clientMsgId, convId, senderId, msgType, content, now);
                receiptDao.insertSent(c, mid, recipients, now);
                if (a != null && !attDao.linkToMessage(c, attachmentId, mid, senderId)) throw err(ErrorCode.ERR_MEDIA_004, "Tệp đính kèm không còn khả dụng");
                return new Object[] {mid, a == null ? null : attachmentView(a)};
              });
      id = (Long) saved[0];
      att = (AttachmentView) saved[1];
    } catch (SQLException e) {
      if (e.getErrorCode() == 1062) { // thua cuộc đua cùng clientMsgId với lần gửi song song
        Optional<MessageDAO.Existing> again = read(c -> msgDao.findExisting(c, senderId, clientMsgId));
        if (again.isPresent()) return duplicate(again.get(), clientMsgId);
      }
      throw sys(e);
    }
    MessageView view = new MessageView(id, convId, profile(senderId), msgType, content, att, now, null, null, null);
    return new Stored(new Ack(clientMsgId, id, convId, now, "SENT"), view, false);
  }

  private static Stored duplicate(MessageDAO.Existing e, String clientMsgId) {
    return new Stored(new Ack(clientMsgId, e.messageId(), e.conversationId(), e.serverTimeMs(), "SENT"), null, true);
  }

  // ----------------------------------------------------------- REACTIONS

  public Packet toggleReaction(ClientSession s, Packet p) {
    ReactionReq r = body(p, ReactionReq.class);
    warnSpoofedSender(s, p);
    if (r.conversationId() == null || r.messageId() == null || r.emojiCode() == null) {
      throw err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId, messageId hoặc emojiCode");
    }
    String emoji = canonicalReaction(r.emojiCode());
    long me = s.getUserId();
    long convId = r.conversationId();
    long msgId = r.messageId();
    Set<Long> members = groups.members(convId);
    if (!members.contains(me)) throw err(ErrorCode.ERR_CHAT_001, null);

    ReactionUpdated upd =
        tx(
            c -> {
              if (msgDao.conversationOf(c, msgId).orElse(-1L) != convId) throw err(ErrorCode.ERR_CHAT_003, "Tin nhắn không tồn tại");
              boolean removed = msgDao.removeReaction(c, msgId, me, emoji);
              if (!removed) msgDao.addReaction(c, msgId, me, emoji, TimeUtil.nowMs());
              return new ReactionUpdated(convId, msgId, me, emoji, removed ? "REMOVE" : "ADD", msgDao.summary(c, msgId));
            });
    pushTo(members, me, Packet.of(null, PacketType.MSG_REACTION_UPDATED, upd));
    return Packet.of(p.requestId(), PacketType.MSG_REACTION_UPDATED, upd);
  }

  /** @throws AuthException ERR_CHAT_002 nếu quá 4 code point hoặc ngoài whitelist. */
  static String canonicalReaction(String raw) {
    if (raw.codePointCount(0, raw.length()) > 4) throw err(ErrorCode.ERR_CHAT_002, "Emoji không hợp lệ");
    String canonical = REACTIONS.get(raw.replace(VARIATION_SELECTOR, ""));
    if (canonical == null) throw err(ErrorCode.ERR_CHAT_002, "Emoji không nằm trong danh sách cho phép");
    return canonical;
  }

  // ------------------------------------------------------------- HISTORY

  public Packet convList(ClientSession s, Packet p) {
    long me = s.getUserId();
    List<ConvView> views =
        read(
            c -> {
              List<ConversationDAO.ListRow> rows = convDao.listForUser(c, me);
              List<Long> convIds = rows.stream().map(ConversationDAO.ListRow::conversationId).toList();
              List<Long> lastIds = rows.stream().map(ConversationDAO.ListRow::lastMessageId).filter(Objects::nonNull).toList();
              Map<Long, MessageDAO.Row> lastById = new HashMap<>();
              for (MessageDAO.Row m : msgDao.findByIds(c, lastIds)) lastById.put(m.messageId(), m);
              Map<Long, List<ConversationDAO.MemberRow>> members = convDao.membersOf(c, convIds);
              Map<Long, String> lastStates = receiptDao.aggregateStates(c, lastById.values().stream().filter(m -> m.senderId() == me).map(MessageDAO.Row::messageId).toList());
              List<ConvView> out = new ArrayList<>();
              for (ConversationDAO.ListRow row : rows) {
                List<ConversationDAO.MemberRow> ms = members.getOrDefault(row.conversationId(), List.of());
                groups.remember(row.conversationId(), ms.stream().map(ConversationDAO.MemberRow::userId).toList());
                MessageDAO.Row last = row.lastMessageId() == null ? null : lastById.get(row.lastMessageId());
                out.add(
                    new ConvView(
                        row.conversationId(), row.type(), row.name(), row.unread(), row.updatedAt(),
                        last == null ? null : view(last, null, null, lastStates.get(last.messageId())),
                        ms.stream()
                            .map(m -> new MemberView(m.userId(), m.username(), m.displayName(), m.avatarUrl(), m.role(),
                                sessions.containsKey(m.userId()) ? "ONLINE" : "OFFLINE", m.lastSeenAt()))
                            .toList()));
              }
              return out;
            });
    return Packet.of(p.requestId(), PacketType.CONV_LIST_RESULT, Map.of("conversations", views));
  }

  public Packet historyFetch(ClientSession s, Packet p) {
    HistoryFetchReq r = body(p, HistoryFetchReq.class);
    if (r.conversationId() == null) throw err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    long me = s.getUserId();
    long convId = r.conversationId();
    if (!groups.members(convId).contains(me)) throw err(ErrorCode.ERR_CHAT_001, null);
    int limit = r.limit() == null ? DEFAULT_HISTORY_LIMIT : Math.max(1, Math.min(MAX_HISTORY_LIMIT, r.limit()));
    Long before = r.beforeMessageId();

    Map<String, Object> result =
        read(
            c -> {
              List<MessageDAO.Row> rows = new ArrayList<>(msgDao.history(c, convId, before, limit + 1));
              boolean hasMore = rows.size() > limit;
              if (hasMore) rows.remove(rows.size() - 1); // bỏ tin thừa (cũ nhất) dùng để dò hasMore
              Collections.reverse(rows); // cũ → mới
              List<Long> ids = rows.stream().map(MessageDAO.Row::messageId).toList();
              Map<Long, Map<String, Integer>> summaries = msgDao.summaries(c, ids);
              Map<Long, List<String>> mine = msgDao.reactionsOf(c, me, ids);
              Map<Long, String> states = receiptDao.aggregateStates(c, rows.stream().filter(m -> m.senderId() == me).map(MessageDAO.Row::messageId).toList());
              List<MessageView> views = new ArrayList<>();
              for (MessageDAO.Row m : rows) {
                views.add(view(m, summaries.getOrDefault(m.messageId(), Map.of()), mine.getOrDefault(m.messageId(), List.of()), states.get(m.messageId())));
              }
              Map<String, Object> out = new LinkedHashMap<>();
              out.put("conversationId", convId);
              out.put("hasMore", hasMore);
              out.put("nextCursorId", hasMore ? ids.get(0) : null);
              out.put("messages", views);
              return out;
            });
    return Packet.of(p.requestId(), PacketType.HISTORY_RESULT, result);
  }

  public Packet historySearch(ClientSession s, Packet p) {
    HistorySearchReq r = body(p, HistorySearchReq.class);
    String kw = r.keyword() == null ? "" : r.keyword().trim();
    if (kw.isEmpty() || kw.codePointCount(0, kw.length()) > 100) throw err(ErrorCode.ERR_CHAT_002, "Từ khóa phải từ 1-100 ký tự");
    long me = s.getUserId();
    Long convId = r.conversationId();
    if (convId != null && !groups.members(convId).contains(me)) throw err(ErrorCode.ERR_CHAT_001, null);
    int limit = r.limit() == null ? DEFAULT_SEARCH_LIMIT : Math.max(1, Math.min(MAX_HISTORY_LIMIT, r.limit()));

    List<MessageDAO.SearchHit> hits =
        read(
            c -> {
              List<MessageDAO.SearchHit> found = kw.length() >= 3 ? msgDao.searchFulltext(c, me, convId, kw, limit) : List.of();
              return found.isEmpty() ? msgDao.searchLike(c, me, convId, kw, limit) : found;
            });
    List<SearchHitView> views = hits.stream().map(h -> new SearchHitView(h.messageId(), h.conversationId(), snippet(h.content(), kw), h.serverTimeMs())).toList();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("conversationId", convId);
    out.put("results", views);
    return Packet.of(p.requestId(), PacketType.HISTORY_SEARCH_RESULT, out);
  }

  private static String snippet(String content, String keyword) {
    if (content == null) return "";
    int cps = content.codePointCount(0, content.length());
    if (cps <= SNIPPET_CHARS) return content;
    int at = content.toLowerCase().indexOf(keyword.toLowerCase());
    int startCp = at < 0 ? 0 : Math.max(0, content.codePointCount(0, at) - SNIPPET_CHARS / 4);
    int start = content.offsetByCodePoints(0, startCp);
    int end = content.offsetByCodePoints(start, Math.min(SNIPPET_CHARS, cps - startCp));
    return (startCp > 0 ? "…" : "") + content.substring(start, end) + (end < content.length() ? "…" : "");
  }

  // ------------------------------------------------- TYPING & RECEIPTS (F10)

  /** TYPING_START/STOP: chỉ relay, không ghi MySQL. @return null (không có phản hồi). */
  public Packet typing(ClientSession s, Packet p, boolean typing) {
    ConvRef r = body(p, ConvRef.class);
    if (r.conversationId() == null) throw err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId");
    long me = s.getUserId();
    Set<Long> members = groups.members(r.conversationId());
    if (!members.contains(me)) throw err(ErrorCode.ERR_CHAT_001, null);
    // [ÔN TẬP] Chuyển tiếp TYPING_INDICATOR cho thành viên khác, KHÔNG ghi DB
    pushTo(members, me, Packet.of(null, PacketType.TYPING_INDICATOR, new TypingIndicator(r.conversationId(), me, profile(me).displayName(), typing)));
    return null;
  }

  /** MSG_DELIVERED_ACK: SENT → DELIVERED một chiều; chỉ khi có thay đổi mới báo cho người gửi. @return null. */
  public Packet deliveredAck(ClientSession s, Packet p) {
    ReceiptReq r = body(p, ReceiptReq.class);
    if (r.conversationId() == null || r.messageId() == null) throw err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId hoặc messageId");
    long me = s.getUserId();
    long convId = r.conversationId();
    long msgId = r.messageId();
    if (!groups.members(convId).contains(me)) throw err(ErrorCode.ERR_CHAT_001, null);
    long now = TimeUtil.nowMs();
    Long sender =
        tx(
            c -> {
              MessageDAO.Header h = msgDao.header(c, msgId).filter(x -> x.conversationId() == convId).orElseThrow(() -> err(ErrorCode.ERR_CHAT_003, "Tin nhắn không tồn tại"));
              // [ÔN TẬP] SENT -> DELIVERED; chỉ khi thật sự đổi mới trả về người gửi
              return receiptDao.markDelivered(c, msgId, me, now) ? h.senderId() : null;
            });
    // [ÔN TẬP] Báo người gửi: "Đã nhận"
    if (sender != null) pushTo(Set.of(sender), me, Packet.of(null, PacketType.MSG_STATE_UPDATED, new StateUpdated(convId, msgId, me, "DELIVERED", now)));
    return null;
  }

  /**
   * Gọi sau LOGIN thành công: tin nhận lúc offline (SENT) → DELIVERED hàng loạt, rồi báo MSG_STATE_UPDATED cho từng người gửi đang online.
   * Lỗi ở đây không được làm hỏng đăng nhập.
   */
  public void deliverOnLogin(long me) {
    try {
      long now = TimeUtil.nowMs();
      // [ÔN TẬP] Vừa đăng nhập: mọi tin nhận lúc offline -> DELIVERED hàng loạt
      for (ReceiptDAO.Delivered d : tx(c -> receiptDao.markAllDelivered(c, me, now))) {
        pushTo(Set.of(d.senderId()), me, Packet.of(null, PacketType.MSG_STATE_UPDATED, new StateUpdated(d.conversationId(), d.upToMessageId(), me, "DELIVERED", now)));
      }
    } catch (RuntimeException e) {
      log.warn("Đánh dấu DELIVERED lúc đăng nhập lỗi cho user {}: {}", me, e.toString());
    }
  }

  /** MSG_READ_RECEIPT: tiến con trỏ đã đọc + đánh dấu READ mọi receipt chưa đọc của hội thoại tới lastReadMessageId. @return null. */
  public Packet readReceipt(ClientSession s, Packet p) {
    ReceiptReq r = body(p, ReceiptReq.class);
    if (r.conversationId() == null || r.lastReadMessageId() == null) throw err(ErrorCode.ERR_CHAT_002, "Thiếu conversationId hoặc lastReadMessageId");
    long me = s.getUserId();
    long convId = r.conversationId();
    long upTo = r.lastReadMessageId();
    if (!groups.members(convId).contains(me)) throw err(ErrorCode.ERR_CHAT_001, null);
    long now = TimeUtil.nowMs();
    Set<Long> senders =
        tx(
            c -> {
              if (msgDao.header(c, upTo).filter(x -> x.conversationId() == convId).isEmpty()) throw err(ErrorCode.ERR_CHAT_003, "Tin nhắn không tồn tại");
              // [ÔN TẬP] Lưu con trỏ "đã đọc tới tin nào"
              convDao.advanceReadCursor(c, convId, me, upTo);
              // [ÔN TẬP] SENT/DELIVERED -> READ
              return receiptDao.markRead(c, convId, me, upTo, now);
            });
    // [ÔN TẬP] Báo người gửi: "Đã xem"
    if (!senders.isEmpty()) pushTo(senders, me, Packet.of(null, PacketType.MSG_STATE_UPDATED, new StateUpdated(convId, upTo, me, "READ", now)));
    return null;
  }

  // ------------------------------------------------------------- PROFILE

  public Packet profileUpdate(ClientSession s, Packet p) {
    ProfileUpdateReq r = body(p, ProfileUpdateReq.class);
    warnSpoofedSender(s, p);
    String name = r.displayName() == null ? "" : r.displayName().trim();
    if (name.isEmpty() || name.codePointCount(0, name.length()) > 100) throw err(ErrorCode.ERR_CHAT_002, "Tên hiển thị phải từ 1-100 ký tự");
    if (r.avatarAttachmentId() != null) log.debug("avatarAttachmentId bị bỏ qua: ảnh đại diện thuộc Milestone 5");
    long me = s.getUserId();
    UserProfileDTO old = profile(me);
    Set<Long> audience =
        tx(
            c -> {
              userDao.updateDisplayName(c, me, name);
              return convDao.coMemberIds(c, me);
            });
    UserProfileDTO updated = new UserProfileDTO(me, old.username(), name, old.avatarUrl());
    userProfileCache.put(me, updated);
    s.setDisplayName(name);
    ProfileUpdated payload = new ProfileUpdated(me, name, updated.avatarUrl());
    pushTo(audience, me, Packet.of(null, PacketType.USER_PROFILE_UPDATED, payload));
    return Packet.of(p.requestId(), PacketType.USER_PROFILE_UPDATED, payload);
  }

  // ------------------------------------------------------------- helpers

  /** Hồ sơ người dùng qua cache; user không còn → tên fallback (không cache). */
  UserProfileDTO profile(long userId) {
    UserProfileDTO cached = userProfileCache.get(userId);
    if (cached != null) return cached;
    Optional<UserProfileDTO> found = read(c -> userDao.findProfile(c, userId));
    if (found.isEmpty()) return deletedUser(userId);
    userProfileCache.put(userId, found.get());
    return found.get();
  }

  private static UserProfileDTO deletedUser(long userId) {
    return new UserProfileDTO(userId, "deleted", "Người dùng đã xóa", null);
  }

  private static AttachmentView attachmentView(Attachment a) {
    return new AttachmentView(a.attachmentId(), a.originalName(), a.mimeType(), a.fileSizeBytes(), a.sha256Checksum(), a.thumbnailPath() != null, a.durationMs(), a.width(), a.height());
  }

  private static MessageView view(MessageDAO.Row m, Map<String, Integer> reactions, List<String> mine, String state) {
    UserProfileDTO sender =
        m.username() == null ? deletedUser(m.senderId()) : new UserProfileDTO(m.senderId(), m.username(), m.displayName(), m.avatarUrl());
    MessageDAO.AttachmentRow a = m.attachment();
    AttachmentView att =
        a == null ? null : new AttachmentView(a.attachmentId(), a.originalName(), a.mimeType(), a.fileSizeBytes(), a.sha256(), a.hasThumbnail(), a.durationMs(), a.width(), a.height());
    return new MessageView(m.messageId(), m.conversationId(), sender, m.msgType(), m.content(), att, m.serverTimeMs(), reactions, mine, state);
  }

  /** Đẩy gói cho các user đang online (bỏ qua exceptUserId). send() không chặn: hàng đợi đầy → ngắt client chậm. */
  void pushTo(Collection<Long> userIds, long exceptUserId, Packet pkt) {
    for (long id : userIds) {
      if (id == exceptUserId) continue;
      ClientSession cs = sessions.get(id);
      if (cs != null) cs.send(pkt);
    }
  }

  /** Client có thể nhét "senderId" giả vào payload — luôn bị bỏ qua, chỉ ghi cảnh báo (ADR-004). */
  static void warnSpoofedSender(ClientSession s, Packet p) {
    if (p.payload() != null && p.payload().has("senderId")) {
      String claimed = p.payload().get("senderId").toString();
      log.warn("Bỏ qua senderId giả mạo '{}' từ user {}", claimed.length() > 40 ? claimed.substring(0, 40) : claimed, s.getUserId());
    }
  }

  static String requireClientMsgId(String id) {
    if (id == null || id.length() != 36) throw err(ErrorCode.ERR_CHAT_002, "clientMsgId phải là UUID");
    try {
      UUID.fromString(id);
    } catch (IllegalArgumentException e) {
      throw err(ErrorCode.ERR_CHAT_002, "clientMsgId phải là UUID");
    }
    return id;
  }

  private static final Set<String> MSG_TYPES = Set.of("TEXT", "FILE", "IMAGE", "VIDEO", "SOUND");

  /** TEXT: bắt buộc có nội dung, không attachmentId. FILE/IMAGE/VIDEO/SOUND: bắt buộc attachmentId, nội dung (chú thích) tùy chọn. */
  static String requireText(String msgType, String content, String attachmentId) {
    if (msgType == null || !MSG_TYPES.contains(msgType)) throw err(ErrorCode.ERR_CHAT_002, "msgType không hợp lệ");
    boolean media = !"TEXT".equals(msgType);
    if (media != (attachmentId != null)) throw err(ErrorCode.ERR_CHAT_002, media ? "Tin nhắn tệp phải kèm attachmentId" : "Tin nhắn TEXT không được kèm attachmentId");
    if (media && (content == null || content.isBlank())) return "";
    if (content == null || content.isBlank()) throw err(ErrorCode.ERR_CHAT_002, "Nội dung tin nhắn không được rỗng");
    if (content.codePointCount(0, content.length()) > MAX_CONTENT_CHARS) throw err(ErrorCode.ERR_CHAT_002, "Tin nhắn tối đa " + MAX_CONTENT_CHARS + " ký tự");
    return content;
  }

  static <T> T body(Packet p, Class<T> type) {
    if (p.payload() == null || !p.payload().isObject()) throw err(ErrorCode.ERR_CHAT_002, "Thiếu payload");
    try {
      return JsonUtil.convert(p.payload(), type);
    } catch (IllegalArgumentException e) {
      throw err(ErrorCode.ERR_CHAT_002, "Dữ liệu gói tin không hợp lệ");
    }
  }

  static AuthException err(ErrorCode code, String message) {
    return new AuthException(code, message);
  }

  static AuthException sys(Exception e) {
    log.error("Internal error", e);
    return new AuthException(ErrorCode.ERR_SYS_500, null);
  }

  <T> T read(DbPool.SqlWork<T> work) {
    try {
      return pool.read(work);
    } catch (SQLException e) {
      throw sys(e);
    }
  }

  <T> T tx(DbPool.SqlWork<T> work) {
    try {
      return pool.tx(work);
    } catch (SQLException e) {
      throw sys(e);
    }
  }
}
