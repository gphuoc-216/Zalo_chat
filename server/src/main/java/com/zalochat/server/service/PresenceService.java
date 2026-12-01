package com.zalochat.server.service;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.dao.ConversationDAO;
import com.zalochat.server.dao.FriendDAO;
import com.zalochat.server.network.ClientSession;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.TimeUtil;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** F10: phát PRESENCE_UPDATE cho người chung hội thoại + quét "zombie" (client im lặng quá timeout bị ngắt). */
public final class PresenceService implements AutoCloseable {

  public record Presence(long userId, String status, long lastSeenAt) {}

  private static final Logger log = LoggerFactory.getLogger(PresenceService.class);

  private final DbPool pool;
  private final Map<Long, ClientSession> sessions;
  private final long scanIntervalMs;
  private final long timeoutMs;
  private final ConversationDAO convDao = new ConversationDAO();
  private final FriendDAO friendDao = new FriendDAO();
  private final ScheduledExecutorService scanner =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "heartbeat-scanner");
            t.setDaemon(true);
            return t;
          });

  /** Mặc định của hệ thống: quét mỗi 10 000 ms, ngắt phiên quá 45 000 ms không có PING; test truyền giá trị nhỏ hơn. */
  public PresenceService(DbPool pool, Map<Long, ClientSession> sessions, long scanIntervalMs, long timeoutMs) {
    this.pool = pool;
    this.sessions = sessions;
    this.scanIntervalMs = scanIntervalMs;
    this.timeoutMs = timeoutMs;
  }

  public void start() {
    // [ÔN TẬP] Mỗi 10 s quét 1 lần
    scanner.scheduleWithFixedDelay(this::scan, scanIntervalMs, scanIntervalMs, TimeUnit.MILLISECONDS);
  }

  /** Đóng socket zombie; luồng đọc của session sẽ chạy closeOnce → dọn dẹp + OFFLINE đúng 1 lần. */
  void scan() {
    try {
      long now = TimeUtil.nowMs();
      // [ÔN TẬP] Duyệt mọi phiên đang online
      for (ClientSession s : sessions.values()) {
        // [ÔN TẬP] Quá 45 s không có PING = kết nối "zombie" (rút dây mạng, treo máy)
        if (now - s.getLastHeartbeatMs() > timeoutMs) {
          log.info("Heartbeat timeout ({} ms): ngắt user {}", now - s.getLastHeartbeatMs(), s.getUserId());
          // [ÔN TẬP] Đóng socket -> luồng đọc thoát -> closeOnce -> ghi OFFLINE
          s.close();
        }
      }
    // [ÔN TẬP] Bắt lỗi để lịch quét không bị hủy
    } catch (RuntimeException e) { // không để lỗi bất ngờ làm dừng lịch quét
      log.error("Heartbeat scan failed", e);
    }
  }

  /** Báo cho các user ĐANG ONLINE có chung ít nhất 1 hội thoại với userId. */
  public void announce(long userId, String status, long lastSeenAt) {
    Set<Long> audience;
    try {
      audience = pool.read(c -> {
        // [ÔN TẬP] Người cần báo = ai có chung hội thoại với mình...
        Set<Long> ids = new java.util.LinkedHashSet<>(convDao.coMemberIds(c, userId));
        // [ÔN TẬP] ...cộng thêm bạn bè
        ids.addAll(friendDao.friendIds(c, userId)); // bạn bè chưa nhắn tin vẫn thấy chấm Online
        return ids;
      });
    } catch (SQLException e) {
      log.warn("Không lấy được danh sách người chung hội thoại để báo presence: {}", e.getMessage());
      return;
    }
    // [ÔN TẬP] Gói PRESENCE_UPDATE {userId, ONLINE/OFFLINE, lastSeenAt}
    Packet pkt = Packet.of(null, PacketType.PRESENCE_UPDATE, new Presence(userId, status, lastSeenAt));
    for (long id : audience) {
      if (id == userId) continue;
      ClientSession cs = sessions.get(id);
      // [ÔN TẬP] Chỉ gửi cho người đang online
      if (cs != null) cs.send(pkt);
    }
  }

  @Override
  public void close() {
    scanner.shutdownNow();
  }
}
