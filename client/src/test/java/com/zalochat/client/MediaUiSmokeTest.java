package com.zalochat.client;

import static org.junit.jupiter.api.Assertions.*;

import com.zalochat.client.ui.MediaBubblesProbe;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import org.junit.jupiter.api.Test;

/** Dựng thử 5 loại bong bóng media + nạp zalochat.css trên FX thread thật (không cần server). Bỏ qua nếu máy không có màn hình. */
class MediaUiSmokeTest {

  @Test
  void bubblesBuildAndStylesheetLoads() throws Exception {
    CountDownLatch up = new CountDownLatch(1);
    try {
      Platform.startup(up::countDown);
    } catch (IllegalStateException alreadyStarted) {
      up.countDown();
    } catch (UnsupportedOperationException noDisplay) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "SKIP: không có JavaFX toolkit/màn hình");
    }
    assertTrue(up.await(15, TimeUnit.SECONDS));
    AtomicReference<Throwable> err = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    Platform.runLater(() -> {
      try {
        assertEquals(6, MediaBubblesProbe.buildAll());
      } catch (Throwable t) {
        err.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(30, TimeUnit.SECONDS));
    if (err.get() != null) throw new AssertionError(err.get());
  }
}
