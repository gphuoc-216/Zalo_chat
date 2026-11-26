package com.zalochat.shared.util;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** Thời gian: server sinh epoch-millis UTC; client đổi sang múi giờ máy khi hiển thị (ADR-003). Chỉ dùng DateTimeFormatter (thread-safe). */
public final class TimeUtil {

  private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
  private static final DateTimeFormatter FULL = DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy");
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

  private TimeUtil() {}

  public static long nowMs() {
    return Instant.now().toEpochMilli();
  }

  public static String format(long epochMs, ZoneId zone) {
    return DISPLAY.format(Instant.ofEpochMilli(epochMs).atZone(zone));
  }

  /** "HH:mm" — giờ hiển thị trong bong bóng. */
  public static String formatClock(long epochMs, ZoneId zone) {
    return CLOCK.format(Instant.ofEpochMilli(epochMs).atZone(zone));
  }

  /** "HH:mm:ss dd/MM/yyyy" — nội dung tooltip. */
  public static String formatFull(long epochMs, ZoneId zone) {
    return FULL.format(Instant.ofEpochMilli(epochMs).atZone(zone));
  }

  /** Nhãn thanh phân cách ngày: "Hôm nay" / "Hôm qua" / dd/MM/yyyy. nowMs là giờ server đã bù lệch. */
  public static String dateDivider(long epochMs, long nowMs, ZoneId zone) {
    LocalDate d = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate();
    LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
    if (d.equals(today)) return "Hôm nay";
    if (d.equals(today.minusDays(1))) return "Hôm qua";
    return DATE.format(d);
  }

  /** Thời gian tương đối cho danh sách hội thoại: "Vừa xong", "5 phút", "3 giờ", "2 ngày", rồi dd/MM/yyyy. */
  public static String relative(long epochMs, long nowMs, ZoneId zone) {
    long diffSec = Math.max(0, (nowMs - epochMs) / 1000);
    if (diffSec < 60) return "Vừa xong";
    if (diffSec < 3600) return (diffSec / 60) + " phút";
    if (diffSec < 86_400) return (diffSec / 3600) + " giờ";
    if (diffSec < 7 * 86_400L) return (diffSec / 86_400) + " ngày";
    return DATE.format(Instant.ofEpochMilli(epochMs).atZone(zone));
  }
}
