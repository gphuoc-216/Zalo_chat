package com.zalochat.server;

import com.zalochat.server.config.DbPool;
import com.zalochat.server.config.ServerConfig;
import com.zalochat.server.config.SslContextFactory;
import com.zalochat.server.dao.UserDAO;
import com.zalochat.server.network.BinaryMediaServer;
import com.zalochat.server.network.ControlServer;
import com.zalochat.server.service.MailOtpService;
import com.zalochat.server.service.MediaService;
import javax.net.ssl.SSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Khởi động server (ARCHITECTURE §5): DbPool → reset OFFLINE → TLS → BinaryMediaServer (:5001) + ControlServer (:5000). */
public final class ServerMain {

  private static final Logger log = LoggerFactory.getLogger(ServerMain.class);

  public static void main(String[] args) throws Exception {
    ServerConfig cfg;
    DbPool pool;
    SSLContext ssl;
    try {
      cfg = ServerConfig.load();
      byte[] secret = cfg.transferTokenSecret(); // fail-fast nếu thiếu
      pool = new DbPool(cfg);
      new UserDAO(pool).resetAllOffline();
      ssl = SslContextFactory.create(cfg);
      MailOtpService mail = MailOtpService.from(cfg);
      if (cfg.smtpHost() == null && !cfg.mailDevLog()) {
        log.warn("SMTP_HOST chưa cấu hình và MAIL_DEV_LOG!=true: đăng ký sẽ trả ERR_MAIL_001");
      }
      MediaService media = new MediaService(pool, secret, cfg.storageDir());
      BinaryMediaServer binary = new BinaryMediaServer(ssl, cfg.mediaPort(), media);
      binary.start();
      ControlServer control = new ControlServer(ssl, cfg.controlPort(), pool, mail, secret, media);
      control.start();
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    control.close();
                    binary.close();
                    media.close();
                    mail.close();
                    pool.close();
                  },
                  "shutdown"));
    } catch (IllegalStateException e) { // thiếu cấu hình
      System.err.println("Cấu hình lỗi: " + e.getMessage());
      System.exit(1);
      return;
    }
    Thread.currentThread().join(); // giữ tiến trình; Ctrl+C kích hoạt shutdown hook
  }
}
