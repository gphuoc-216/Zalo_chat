package com.zalochat.server.tools;

import com.zalochat.server.config.ServerConfig;
import com.zalochat.server.service.MailOtpService;
import java.security.SecureRandom;

/**
 * Chạy TAY (không thuộc mvn test) để thử gửi 1 email OTP thật qua SMTP đã cấu hình (SMTP_HOST/PORT/USER/PASSWORD/FROM).
 * Dùng: scripts\smtp-check.ps1 [email-nhan]   (mặc định gửi cho chính SMTP_USER). Không in mật khẩu.
 */
public final class SmtpSmokeCheck {
  private SmtpSmokeCheck() {}

  public static void main(String[] args) {
    ServerConfig c = ServerConfig.load();
    if (c.smtpHost() == null || c.smtpHost().isBlank()) {
      System.err.println("FAIL: chua dat SMTP_HOST (mo scripts/load-env.ps1 va dien SMTP_* roi nap lai)");
      System.exit(2);
    }
    String to = args.length > 0 && !args[0].isBlank() ? args[0].trim() : c.smtpUser();
    if (to == null || to.isBlank()) {
      System.err.println("FAIL: khong co dia chi nhan (truyen tham so hoac dat SMTP_USER)");
      System.exit(2);
    }
    String otp = String.format("%06d", new SecureRandom().nextInt(1_000_000));
    System.out.println("SMTP " + c.smtpHost() + ":" + c.smtpPort() + " user=" + c.smtpUser() + " -> gui toi " + to);
    try (MailOtpService mail = MailOtpService.from(c)) {
      mail.sendOtp(to, otp);
      System.out.println("OK: da gui email thu (OTP thu: " + otp + "). Hay kiem tra hop thu (ca muc Spam).");
    } catch (MailOtpService.MailException e) {
      System.err.println("FAIL: " + e.getMessage() + (e.getCause() != null ? " | " + e.getCause().getMessage() : ""));
      System.exit(1);
    }
  }
}
