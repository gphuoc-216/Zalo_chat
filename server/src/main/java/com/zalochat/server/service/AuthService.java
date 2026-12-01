package com.zalochat.server.service;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.dao.OtpDAO;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.shared.model.User;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.HashUtil;
import com.zalochat.shared.util.JsonUtil;
import com.zalochat.shared.util.TimeUtil;
import java.io.IOException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** F01: đăng ký + OTP, đăng nhập (BCrypt, rate limit), transferToken HMAC. KHÔNG log password/otp/transferToken. */
public final class AuthService {

  public static final class AuthException extends RuntimeException {
    public final ErrorCode code;

    public AuthException(ErrorCode code, String message) {
      super(message, null, false, false);
      this.code = code;
    }
  }

  public record RegisterRequest(String username, String email, String displayName, String password) {}
  public record VerifyOtpRequest(String email, String otp) {}
  public record LoginRequest(String username, String password) {}
  public record RegisterPending(String email, int expiresInSec) {}
  public record VerifyOtpOk(String email, boolean verified) {}
  public record LoginResult(
      boolean success, long userId, String username, String displayName, String avatarUrl, long serverTimeMs, String transferToken, String email) {}
  public record TokenRefreshResult(String transferToken, long expiresAtMs) {}

  private static final Logger log = LoggerFactory.getLogger(AuthService.class);
  private static final long OTP_TTL_MS = 300_000;
  private static final long TOKEN_TTL_MS = 900_000;
  private static final long LOCK_MS = 300_000;
  private static final long FAIL_WINDOW_MS = 300_000;
  private static final int MAX_FAILS = 5;
  private static final int MAX_OTP_ATTEMPTS = 3;
  private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_]{4,30}$");
  private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
  private static final Pattern OTP = Pattern.compile("^\\d{6}$");
  /** So sánh giả khi username không tồn tại, để thời gian phản hồi không lộ username nào có thật. */
  private static final String DUMMY_HASH = HashUtil.bcryptHash("dummy-password-for-timing");

  private static final class Bucket {
    int fails;
    long windowStart;
    long lockedUntil;
  }

  private final DbPool pool;
  private final UserDAO userDao;
  private final OtpDAO otpDao;
  private final MailOtpService mail;
  private final byte[] tokenSecret;
  private final ConcurrentHashMap<Long, ClientSession> activeSessions;
  private final PresenceService presence;
  private final ConcurrentHashMap<String, Bucket> loginAttempts = new ConcurrentHashMap<>();
  private final SecureRandom random = new SecureRandom();

  public AuthService(
      DbPool pool, UserDAO userDao, OtpDAO otpDao, MailOtpService mail, byte[] tokenSecret,
      ConcurrentHashMap<Long, ClientSession> activeSessions, PresenceService presence) {
    this.presence = presence;
    this.pool = pool;
    this.userDao = userDao;
    this.otpDao = otpDao;
    this.mail = mail;
    this.tokenSecret = tokenSecret;
    this.activeSessions = activeSessions;
  }

  // ---------------------------------------------------------------- REGISTER

  private record Registered(long userId, long otpId) {}

  public Packet register(ClientSession session, Packet p) {
    RegisterRequest r = body(p, RegisterRequest.class);
    String username = r.username() == null ? "" : r.username().trim();
    String email = r.email() == null ? "" : r.email().trim().toLowerCase(Locale.ROOT);
    String displayName = r.displayName() == null ? "" : r.displayName().trim();
    String password = r.password() == null ? "" : r.password();
    if (!USERNAME.matcher(username).matches()) invalid("Tên đăng nhập gồm 4-30 ký tự chữ, số hoặc dấu gạch dưới");
    if (email.length() > 120 || !EMAIL.matcher(email).matches()) invalid("Email không hợp lệ");
    if (displayName.isEmpty() || displayName.length() > 100) invalid("Tên hiển thị phải từ 1-100 ký tự");
    // BCrypt chỉ dùng 72 byte đầu → chặn mật khẩu dài hơn để không bị cắt ngầm.
    if (password.length() < 8 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72)
      invalid("Mật khẩu phải từ 8 ký tự (tối đa 72 byte)");

    String otp = String.format("%06d", random.nextInt(1_000_000));
    String passwordHash = HashUtil.bcryptHash(password);
    String otpHash = HashUtil.bcryptHash(otp);
    long now = TimeUtil.nowMs();

    Registered reg;
    try {
      reg = persistRegistration(username, email, passwordHash, displayName, otpHash, now);
    } catch (SQLException e) {
      throw sys(e);
    }

    String requestId = p.requestId();
    mail.sendOtpAsync(email, otp)
        .whenComplete(
            (v, err) -> {
              if (err == null) return;
              log.warn("OTP mail failed for user '{}': {}", username, rootMessage(err));
              try {
                otpDao.delete(reg.otpId());
                userDao.deleteUnverified(reg.userId());
              } catch (SQLException e) {
                log.error("Rollback after mail failure failed", e);
              }
              session.send(Packet.error(requestId, ErrorCode.ERR_MAIL_001, null));
            });
    return Packet.of(requestId, PacketType.REGISTER_PENDING_OTP, new RegisterPending(email, (int) (OTP_TTL_MS / 1000)));
  }

  private Registered persistRegistration(String username, String email, String passwordHash, String displayName, String otpHash, long now)
      throws SQLException {
    try (Connection c = pool.getConnection()) {
      c.setAutoCommit(false);
      try {
        long userId = upsertUnverified(c, username, email, passwordHash, displayName, now);
        otpDao.invalidateActive(c, email, OtpDAO.PURPOSE_REGISTER);
        long otpId = otpDao.insert(c, email, otpHash, OtpDAO.PURPOSE_REGISTER, now + OTP_TTL_MS, now);
        c.commit();
        return new Registered(userId, otpId);
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    }
  }

  private long upsertUnverified(Connection c, String username, String email, String passwordHash, String displayName, long now)
      throws SQLException {
    Optional<User> byName = userDao.findByUsername(c, username);
    if (byName.isPresent()) {
      User u = byName.get();
      // Đăng ký lại chỉ được phép với tài khoản CHƯA xác thực và đúng email đó (cũng là cách xin OTP mới).
      if (u.verified() || !u.email().equalsIgnoreCase(email)) throw duplicate();
      userDao.updateUnverified(c, u.userId(), passwordHash, displayName);
      return u.userId();
    }
    if (userDao.findByEmail(c, email).isPresent()) throw duplicate();
    try {
      return userDao.insertUnverified(c, username, email, passwordHash, displayName, now);
    } catch (SQLIntegrityConstraintViolationException e) { // SQLState 23000: race trùng username/email
      throw duplicate();
    }
  }

  // ------------------------------------------------------------- VERIFY OTP

  public Packet verifyOtp(ClientSession session, Packet p) {
    VerifyOtpRequest r = body(p, VerifyOtpRequest.class);
    String email = r.email() == null ? "" : r.email().trim().toLowerCase(Locale.ROOT);
    if (r.otp() == null || !OTP.matcher(r.otp()).matches()) throw otpFailed();
    boolean ok;
    try (Connection c = pool.getConnection()) {
      c.setAutoCommit(false);
      try {
        ok = checkAndConsumeOtp(c, email, r.otp());
        c.commit(); // commit cả khi sai để lưu attempts
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    } catch (SQLException e) {
      throw sys(e);
    }
    if (!ok) throw otpFailed();
    return Packet.of(p.requestId(), PacketType.VERIFY_OTP_OK, new VerifyOtpOk(email, true));
  }

  private boolean checkAndConsumeOtp(Connection c, String email, String otp) throws SQLException {
    Optional<OtpDAO.Row> found = otpDao.lockLatestActive(c, email, OtpDAO.PURPOSE_REGISTER);
    if (found.isEmpty()) return false;
    OtpDAO.Row row = found.get();
    if (TimeUtil.nowMs() > row.expiresAt() || row.attempts() >= MAX_OTP_ATTEMPTS) return false;
    if (!HashUtil.bcryptVerify(otp, row.otpHash())) {
      otpDao.incrementAttempts(c, row.otpId());
      return false;
    }
    otpDao.markUsed(c, row.otpId());
    return userDao.markVerified(c, email) > 0;
  }

  // ------------------------------------------------------------------ LOGIN

  public Packet login(ClientSession session, Packet p) {
    LoginRequest r = body(p, LoginRequest.class);
    if (r.username() == null || r.username().isBlank() || r.password() == null || r.password().isEmpty()) {
      throw new AuthException(ErrorCode.ERR_AUTH_002, null);
    }
    String name = r.username().trim();
    String key = name.toLowerCase(Locale.ROOT);
    if (isLocked(key)) throw new AuthException(ErrorCode.ERR_AUTH_003, null);

    Optional<User> found;
    try {
      found = userDao.findByUsername(name);
    } catch (SQLException e) {
      throw sys(e);
    }
    boolean passwordOk;
    if (found.isPresent()) {
      passwordOk = HashUtil.bcryptVerify(r.password(), found.get().passwordHash());
    } else {
      HashUtil.bcryptVerify(r.password(), DUMMY_HASH);
      passwordOk = false;
    }
    if (!passwordOk) {
      throw new AuthException(recordFailure(key) ? ErrorCode.ERR_AUTH_003 : ErrorCode.ERR_AUTH_002, null);
    }
    User u = found.get();
    if (!u.verified()) {
      throw new AuthException(ErrorCode.ERR_AUTH_004, "Tài khoản chưa xác thực email. Hãy đăng ký lại để nhận mã OTP mới.");
    }
    loginAttempts.remove(key);

    // [ÔN TẬP] Gắn danh tính cho phiên
    session.setIdentity(u.userId(), u.username(), u.displayName());
    ClientSession[] kicked = new ClientSession[1];
    // [ÔN TẬP] compute nguyên tử: đặt phiên mới, lấy ra phiên cũ nếu đăng nhập 2 nơi
    activeSessions.compute(
        u.userId(),
        (id, old) -> {
          if (old != null && old != session) kicked[0] = old;
          return session;
        });
    // [ÔN TẬP] Đá phiên cũ bằng FORCE_LOGOUT
    if (kicked[0] != null) kicked[0].kick("Tài khoản đã đăng nhập trên thiết bị khác");
    try {
      // [ÔN TẬP] Ghi MySQL: users.status = ONLINE
      userDao.setOnline(u.userId());
      // [ÔN TẬP] Phiên -> AUTHENTICATED
      session.markAuthenticated();
    } catch (SQLException | IOException e) {
      activeSessions.remove(u.userId(), session);
      throw sys(e);
    }
    log.info("User '{}' logged in", u.username());
    long now = TimeUtil.nowMs();
    // [ÔN TẬP] Báo bạn bè: mình vừa Online
    presence.announce(u.userId(), "ONLINE", now);
    return Packet.of(
        p.requestId(),
        PacketType.LOGIN_RESULT,
        new LoginResult(true, u.userId(), u.username(), u.displayName(), u.avatarUrl(), now, issueToken(u.userId(), now + TOKEN_TTL_MS), u.email()));
  }

  public Packet refreshToken(ClientSession session, Packet p) {
    long exp = TimeUtil.nowMs() + TOKEN_TTL_MS;
    return Packet.of(p.requestId(), PacketType.TOKEN_REFRESH_RESULT, new TokenRefreshResult(issueToken(session.getUserId(), exp), exp));
  }

  /** transferToken = userId.expiresAtMs.HMAC-SHA256(userId.expiresAtMs) */
  private String issueToken(long userId, long expiresAtMs) {
    // [ÔN TẬP] Token Port 5001 = userId.hạn_dùng ...
    String data = userId + "." + expiresAtMs;
    // [ÔN TẬP] ... + chữ ký HMAC-SHA256 bằng khóa bí mật Server -> client không tự chế được
    return data + "." + HashUtil.hmacSha256Hex(tokenSecret, data);
  }

  /** Xác thực transferToken (Port 5001): đúng chữ ký HMAC và chưa hết hạn. @return userId, hoặc -1 nếu sai/hết hạn. Không log token. */
  public static long verifyToken(byte[] secret, String token, long nowMs) {
    if (token == null || token.length() > 200) return -1;
    String[] parts = token.split("\\.");
    if (parts.length != 3) return -1;
    String expected = HashUtil.hmacSha256Hex(secret, parts[0] + "." + parts[1]);
    // [ÔN TẬP] So chữ ký thời gian hằng (chống timing attack)
    if (!java.security.MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.UTF_8), parts[2].getBytes(java.nio.charset.StandardCharsets.UTF_8))) return -1;
    try {
      return Long.parseLong(parts[1]) > nowMs ? Long.parseLong(parts[0]) : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** Gọi đúng 1 lần khi session đóng (qua ClientSession.closeOnce). */
  public void onSessionClosed(ClientSession s) {
    long uid = s.getUserId();
    // Chỉ ghi OFFLINE nếu session này vẫn là phiên đang active; phiên bị đá thì user đã ONLINE ở phiên mới.
    // [ÔN TẬP] Chỉ xóa nếu ĐÚNG phiên này (phiên bị đá không ghi Offline nhầm)
    if (uid != 0 && activeSessions.remove(uid, s)) {
      long now = TimeUtil.nowMs();
      try {
        // [ÔN TẬP] Ghi MySQL: OFFLINE + last_seen
        userDao.setOffline(uid, now);
      } catch (SQLException e) {
        log.error("Cannot set user offline", e);
      }
      // [ÔN TẬP] Báo bạn bè: Offline
      presence.announce(uid, "OFFLINE", now);
    }
  }

  // ---------------------------------------------------------- rate limiting

  private boolean isLocked(String key) {
    Bucket b = loginAttempts.get(key);
    if (b == null) return false;
    synchronized (b) {
      return b.lockedUntil > TimeUtil.nowMs();
    }
  }

  /** @return true nếu lần sai này kích hoạt khóa (sai > 5 lần / 5 phút). */
  private boolean recordFailure(String key) {
    long now = TimeUtil.nowMs();
    if (loginAttempts.size() > 10_000) {
      loginAttempts.entrySet().removeIf(e -> e.getValue().lockedUntil < now && now - e.getValue().windowStart > FAIL_WINDOW_MS);
    }
    Bucket b = loginAttempts.computeIfAbsent(key, k -> new Bucket());
    synchronized (b) {
      if (now - b.windowStart > FAIL_WINDOW_MS) {
        b.windowStart = now;
        b.fails = 0;
      }
      if (++b.fails > MAX_FAILS) {
        b.lockedUntil = now + LOCK_MS;
        b.fails = 0;
        return true;
      }
      return false;
    }
  }

  // ---------------------------------------------------------------- helpers

  private static <T> T body(Packet p, Class<T> type) {
    if (p.payload() == null || !p.payload().isObject()) invalid("Thiếu payload");
    return JsonUtil.convert(p.payload(), type);
  }

  private static void invalid(String message) {
    throw new AuthException(ErrorCode.ERR_CHAT_002, message);
  }

  private static AuthException duplicate() {
    return new AuthException(ErrorCode.ERR_AUTH_005, "Tên đăng nhập hoặc email đã được sử dụng");
  }

  private static AuthException otpFailed() {
    return new AuthException(ErrorCode.ERR_AUTH_004, "Mã OTP sai hoặc đã hết hạn. Hãy đăng ký lại để nhận mã mới.");
  }

  private static AuthException sys(Exception e) {
    log.error("Internal error", e);
    return new AuthException(ErrorCode.ERR_SYS_500, null);
  }

  private static String rootMessage(Throwable t) {
    while (t.getCause() != null) t = t.getCause();
    return t.getMessage();
  }
}
