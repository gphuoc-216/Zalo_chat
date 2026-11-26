package com.zalochat.shared;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zalochat.shared.util.TimeUtil;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

class TimeUtilTest {
  private static final ZoneId Z = ZoneId.of("Asia/Ho_Chi_Minh");

  private static long at(int y, int mo, int d, int h, int mi, int s) {
    return ZonedDateTime.of(y, mo, d, h, mi, s, 0, Z).toInstant().toEpochMilli();
  }

  @Test
  void formatsClockAndFull() {
    long t = at(2026, 11, 25, 9, 5, 7);
    assertEquals("09:05", TimeUtil.formatClock(t, Z));
    assertEquals("09:05:07 25/11/2026", TimeUtil.formatFull(t, Z));
  }

  @Test
  void dateDividerTodayYesterdayOlder() {
    long now = at(2026, 11, 25, 0, 30, 0);
    assertEquals("Hôm nay", TimeUtil.dateDivider(at(2026, 11, 25, 0, 1, 0), now, Z));
    assertEquals("Hôm qua", TimeUtil.dateDivider(at(2026, 11, 24, 23, 59, 0), now, Z));
    assertEquals("23/11/2026", TimeUtil.dateDivider(at(2026, 11, 23, 12, 0, 0), now, Z));
  }

  @Test
  void relativeTime() {
    long now = at(2026, 11, 25, 12, 0, 0);
    assertEquals("Vừa xong", TimeUtil.relative(now - 10_000, now, Z));
    assertEquals("5 phút", TimeUtil.relative(now - 5 * 60_000, now, Z));
    assertEquals("3 giờ", TimeUtil.relative(now - 3 * 3_600_000L, now, Z));
    assertEquals("2 ngày", TimeUtil.relative(now - 2 * 86_400_000L, now, Z));
    assertEquals("01/11/2026", TimeUtil.relative(at(2026, 11, 1, 8, 0, 0), now, Z));
    assertEquals("Vừa xong", TimeUtil.relative(now + 5_000, now, Z), "đồng hồ lệch về tương lai không âm");
  }
}
