package com.zalochat.server.network;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.config.SslContextFactory;
import com.zalochat.server.dao.FriendDAO;
import com.zalochat.server.dao.OtpDAO;
import com.zalochat.server.dao.MessageDAO;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.service.AuthService;
import com.zalochat.server.service.AuthService.AuthException;
import com.zalochat.server.service.CallSignalingService;
import com.zalochat.server.service.GroupCallService;
import com.zalochat.server.service.ChatService;
import com.zalochat.server.service.FriendService;
import com.zalochat.server.service.GroupService;
import com.zalochat.server.service.MediaService;
import com.zalochat.server.service.PresenceService;
import com.zalochat.server.service.ScreenShareService;
import com.zalochat.server.service.MailOtpService;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.NdjsonReader;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.TimeUtil;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Port 5000: TLS 1.2/1.3 + NDJSON. Mỗi client 1 luồng; State Gate chặn gói nghiệp vụ khi chưa đăng nhập. */
public final class ControlServer implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ControlServer.class);
  private static final int MAX_VIOLATIONS = 3;
  private static final Set<PacketType> PRE_AUTH =
      EnumSet.of(PacketType.REGISTER_REQUEST, PacketType.VERIFY_OTP_REQUEST, PacketType.LOGIN_REQUEST, PacketType.PING);

  public record Pong(long serverTimeMs) {}

  private final SSLContext sslContext;
  private final int requestedPort;
  private final ConcurrentHashMap<Long, ClientSession> activeSessions = new ConcurrentHashMap<>();
  private final AuthService auth;
  private final ChatService chat;
  private final PresenceService presence;
  private final GroupService groups;
  private final FriendService friends;
  private final CallSignalingService calls;
  private final ScreenShareService screens;
  private final GroupCallService groupCalls;
  private final MediaService media; // null = máy chủ không bật media (MEDIA_INIT_UPLOAD bị từ chối)
  private final ExecutorService clientPool =
      Executors.newCachedThreadPool(
          r -> {
            Thread t = new Thread(r, "control-client");
            t.setDaemon(true);
            return t;
          });
  private volatile SSLServerSocket serverSocket;
  private Thread acceptThread;

  public ControlServer(SSLContext sslContext, int port, DbPool pool, MailOtpService mail, byte[] tokenSecret) {
    this(sslContext, port, pool, mail, tokenSecret, 10_000, 45_000);
  }

  /** @param heartbeatScanIntervalMs chu kỳ quét zombie (mặc định 10 s); @param heartbeatTimeoutMs im lặng quá ngần này thì bị ngắt (mặc định 45 s). */
  public ControlServer(
      SSLContext sslContext, int port, DbPool pool, MailOtpService mail, byte[] tokenSecret,
      long heartbeatScanIntervalMs, long heartbeatTimeoutMs) {
    this(sslContext, port, pool, mail, tokenSecret, heartbeatScanIntervalMs, heartbeatTimeoutMs, null);
  }

  public ControlServer(SSLContext sslContext, int port, DbPool pool, MailOtpService mail, byte[] tokenSecret, MediaService media) {
    this(sslContext, port, pool, mail, tokenSecret, 10_000, 45_000, media);
  }

  public ControlServer(
      SSLContext sslContext, int port, DbPool pool, MailOtpService mail, byte[] tokenSecret,
      long heartbeatScanIntervalMs, long heartbeatTimeoutMs, MediaService media) {
    this.media = media;
    this.sslContext = sslContext;
    this.requestedPort = port;
    UserDAO userDao = new UserDAO(pool);
    this.presence = new PresenceService(pool, activeSessions, heartbeatScanIntervalMs, heartbeatTimeoutMs);
    this.auth = new AuthService(pool, userDao, new OtpDAO(pool), mail, tokenSecret, activeSessions, presence);
    try {
      MessageDAO.ensureReactionCollation(pool);
    } catch (SQLException e) {
      throw new IllegalStateException("Không chuẩn hóa được collation message_reactions.emoji_code: " + e.getMessage(), e);
    }
    try {
      FriendDAO.ensureFriendshipSchema(pool); // DB cũ tự có bảng friendships, không mất dữ liệu
    } catch (SQLException e) {
      throw new IllegalStateException("Không tạo được bảng friendships: " + e.getMessage(), e);
    }
    this.chat = new ChatService(pool, userDao, activeSessions);
    this.groups = new GroupService(pool, userDao, chat, activeSessions);
    chat.setGroups(groups);
    this.friends = new FriendService(pool, userDao, chat, activeSessions);
    this.calls = new CallSignalingService(chat, userDao, groups, activeSessions);
    this.screens = new ScreenShareService(chat, groups, activeSessions);
    this.groupCalls = new GroupCallService(chat, groups, activeSessions);
    groupCalls.setCalls(calls);
    calls.setGroupCalls(groupCalls);
    if (media != null) media.setScreenShare(screens); // kênh Port 5001 dùng chung phiên chia sẻ
  }

  public void start() throws IOException {
    serverSocket = SslContextFactory.newServerSocket(sslContext, requestedPort);
    acceptThread = new Thread(this::acceptLoop, "control-accept");
    acceptThread.start();
    presence.start();
    log.info("ControlServer listening on port {} (TLS 1.2/1.3)", serverSocket.getLocalPort());
  }

  public int getPort() {
    return serverSocket.getLocalPort();
  }

  private void acceptLoop() {
    SSLServerSocket ss = serverSocket;
    while (!ss.isClosed()) {
      try {
        SSLSocket socket = (SSLSocket) ss.accept();
        clientPool.execute(() -> handle(socket));
      } catch (IOException e) {
        if (!ss.isClosed()) log.warn("accept failed: {}", e.getMessage());
      }
    }
  }

  private void handle(SSLSocket socket) {
    ClientSession session;
    try {
      session = new ClientSession(socket);
    } catch (IOException e) {
      log.debug("session init failed: {}", e.getMessage());
      try {
        socket.close();
      } catch (IOException ce) {
        log.debug("close: {}", ce.getMessage());
      }
      return;
    }
    try {
      session.startTls();
      log.info("Client connected: {}", session.remoteAddress());
      readLoop(session);
    } catch (SSLException e) {
      log.info("TLS handshake rejected from {}: {}", session.remoteAddress(), e.getClass().getSimpleName());
    } catch (SocketTimeoutException e) {
      log.info("Idle/handshake timeout: {}", session.remoteAddress());
    } catch (IOException e) {
      log.debug("Connection ended: {}", e.getMessage());
    } finally {
      session.closeOnce(() -> {
        if (session.getUserId() != 0) {
          // [ÔN TẬP] Phiên đóng: hủy cuộc gọi, dừng chia sẻ, rời phòng họp...
          calls.onDisconnect(session); // kết thúc cuộc gọi / dừng chia sẻ màn hình, báo cho đối phương
          screens.onDisconnect(session);
          groupCalls.onDisconnect(session);
        }
        // [ÔN TẬP] ... rồi ghi OFFLINE + báo bạn bè
        auth.onSessionClosed(session);
      });
    }
  }

  private void readLoop(ClientSession s) throws IOException {
    while (s.getState() != ClientSession.State.CLOSED) {
      String line;
      try {
        line = s.readLine();
      } catch (NdjsonReader.FrameTooLargeException e) {
        s.send(Packet.error(null, ErrorCode.ERR_CHAT_002, "Gói tin vượt quá 64 KB"));
        continue;
      }
      if (line == null) return;
      if (line.isBlank()) continue;
      Packet p;
      try {
        p = Packet.parse(line);
      } catch (IllegalArgumentException e) {
        s.send(Packet.error(null, ErrorCode.ERR_CHAT_002, "Gói tin không hợp lệ"));
        continue;
      }
      dispatch(s, p);
    }
  }

  private void dispatch(ClientSession s, Packet p) {
    PacketType t = p.type();
    // [ÔN TẬP] State Gate: chưa đăng nhập chỉ được REGISTER / OTP / LOGIN / PING
    if (!s.isAuthenticated() && !PRE_AUTH.contains(t)) {
      s.send(Packet.error(p.requestId(), ErrorCode.ERR_AUTH_001, null));
      if (s.registerViolation() > MAX_VIOLATIONS) {
        log.info("Closing {}: too many unauthenticated packets", s.remoteAddress());
        s.closeAfterFlush();
      }
      return;
    }
    try {
      Packet reply;
      switch (t) {
        // [ÔN TẬP] Nhận PING:
        case PING -> {
          // [ÔN TẬP] cập nhật thời điểm "còn sống"
          s.touchHeartbeat();
          // [ÔN TẬP] trả PONG kèm giờ Server
          reply = Packet.of(p.requestId(), PacketType.PONG, new Pong(TimeUtil.nowMs()));
        }
        case REGISTER_REQUEST, VERIFY_OTP_REQUEST, LOGIN_REQUEST -> {
          if (s.isAuthenticated()) throw new AuthException(ErrorCode.ERR_CHAT_002, "Đã đăng nhập");
          reply =
              t == PacketType.REGISTER_REQUEST ? auth.register(s, p)
              : t == PacketType.VERIFY_OTP_REQUEST ? auth.verifyOtp(s, p)
              : auth.login(s, p);
          if (t == PacketType.LOGIN_REQUEST && reply.type() == PacketType.LOGIN_RESULT) chat.deliverOnLogin(s.getUserId());
        }
        case TOKEN_REFRESH_REQUEST -> reply = auth.refreshToken(s, p);
        case LOGOUT_REQUEST -> {
          s.close(); // luồng đọc kết thúc → closeOnce → OFFLINE
          return;
        }
        case USER_SEARCH -> reply = chat.userSearch(s, p);
        case USER_SEARCH_REQUEST -> reply = friends.search(s, p);
        case FRIEND_REQUEST_SEND -> reply = friends.send(s, p);
        case FRIEND_REQUEST_RESPOND -> reply = friends.respond(s, p);
        case FRIEND_LIST_FETCH -> reply = friends.list(s, p);
        case FRIEND_REMOVE -> reply = friends.remove(s, p);
        case CALL_INVITE -> reply = calls.invite(s, p);
        case CALL_ACCEPT -> reply = calls.accept(s, p);
        case CALL_REJECT -> reply = calls.reject(s, p);
        case CALL_END -> reply = calls.end(s, p);
        case SCREEN_SHARE_START -> reply = screens.start(s, p);
        case SCREEN_SHARE_STOP -> reply = screens.stop(s, p);
        case GROUP_CALL_JOIN -> reply = groupCalls.join(s, p);
        case GROUP_CALL_LEAVE -> reply = groupCalls.leave(s, p);
        case P2P_MSG_SEND -> reply = chat.sendP2p(s, p);
        case MSG_REACTION_TOGGLE -> reply = chat.toggleReaction(s, p);
        case CONV_LIST_FETCH -> reply = chat.convList(s, p);
        case HISTORY_FETCH -> reply = chat.historyFetch(s, p);
        case HISTORY_SEARCH -> reply = chat.historySearch(s, p);
        case PROFILE_UPDATE -> reply = chat.profileUpdate(s, p);
        case MEDIA_INIT_UPLOAD -> {
          if (media == null) throw new AuthException(ErrorCode.ERR_CHAT_002, "Máy chủ chưa bật kênh media");
          reply = media.initUpload(s, p);
        }
        case GROUP_CREATE -> reply = groups.create(s, p);
        case GROUP_ADD_MEMBER -> reply = groups.addMember(s, p);
        case GROUP_REMOVE_MEMBER -> reply = groups.removeMember(s, p);
        case GROUP_LEAVE -> reply = groups.leave(s, p);
        case GROUP_MSG_SEND -> reply = groups.send(s, p);
        // [ÔN TẬP] Typing / receipt chuyển cho ChatService xử lý
        case TYPING_START -> reply = chat.typing(s, p, true);
        case TYPING_STOP -> reply = chat.typing(s, p, false);
        case MSG_DELIVERED_ACK -> reply = chat.deliveredAck(s, p);
        case MSG_READ_RECEIPT -> reply = chat.readReceipt(s, p);
        default -> throw new AuthException(ErrorCode.ERR_CHAT_002, "Chức năng chưa được hỗ trợ");
      }
      if (reply != null) s.send(reply); // TYPING_*, MSG_DELIVERED_ACK, MSG_READ_RECEIPT không có phản hồi
    } catch (AuthException e) {
      s.send(Packet.error(p.requestId(), e.code, e.getMessage()));
    } catch (RuntimeException e) {
      log.error("Unhandled error while handling {}", t, e);
      s.send(Packet.error(p.requestId(), ErrorCode.ERR_SYS_500, null));
    }
  }

  public Map<Long, ClientSession> activeSessions() {
    return activeSessions;
  }

  @Override
  public void close() {
    SSLServerSocket ss = serverSocket;
    if (ss != null) {
      try {
        ss.close();
      } catch (IOException e) {
        log.debug("close server socket: {}", e.getMessage());
      }
    }
    activeSessions.values().forEach(ClientSession::close);
    groups.close();
    calls.close();
    presence.close();
    clientPool.shutdownNow();
  }
}
