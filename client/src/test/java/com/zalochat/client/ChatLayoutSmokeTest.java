package com.zalochat.client;

import static org.junit.jupiter.api.Assertions.*;

import com.zalochat.client.media.ScreenShareManager;
import com.zalochat.client.ui.ChatMainController;
import com.zalochat.client.ui.ChatPreviewProbe;
import com.zalochat.client.ui.ScreenShareViewerPane;
import com.zalochat.client.ui.VideoCallDialog;
import com.zalochat.client.ui.VoiceCallDialog;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.layout.BorderPane;
import org.junit.jupiter.api.Test;

/** Bố cục 3 cột kiểu Zalo PC dựng được + CSS nạp được + chuyển tab Tin nhắn / Danh bạ / LAN + xử lý push kết bạn (không cần server). */
class ChatLayoutSmokeTest {

  private static void onFx(Runnable r) throws Exception {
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
        r.run();
      } catch (Throwable t) {
        err.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(30, TimeUnit.SECONDS));
    if (err.get() != null) throw new AssertionError(err.get());
  }

  private static Button nav(Node root, int index) {
    return (Button) root.lookupAll(".nav-btn").toArray(new Node[0])[index];
  }

  /** Cửa sổ cuộc gọi (đến / đi) và cửa sổ xem màn hình dựng được, đồng hồ chạy, đóng nhiều lần không lỗi (không hiện cửa sổ thật). */
  @Test
  void callDialogAndViewerPane_build() throws Exception {
    onFx(() -> {
      Runnable noop = () -> { };
      int[] clicks = {0};
      VoiceCallDialog.Actions actions = new VoiceCallDialog.Actions(noop, noop, () -> clicks[0]++, m -> clicks[0] += m ? 10 : 0);
      VoiceCallDialog incoming = new VoiceCallDialog(null, "Binh", 2, true, actions);
      incoming.showInCallButtons();
      incoming.setConnected(); // khởi động đồng hồ 00:00
      incoming.close();
      incoming.close();
      VoiceCallDialog outgoing = new VoiceCallDialog(null, "Binh", 2, false, actions);
      outgoing.setRinging();
      outgoing.close();

      ScreenShareViewerPane pane = new ScreenShareViewerPane(null, "An", () -> clicks[0]++);
      try {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(640, 360, java.awt.image.BufferedImage.TYPE_INT_RGB);
        pane.offerFrame(ScreenShareManager.encodeJpeg(img, ScreenShareManager.MAX_WIDTH, ScreenShareManager.JPEG_QUALITY));
        pane.offerFrame(new byte[] {1, 2, 3}); // dữ liệu hỏng: bỏ qua, không ném lỗi
      } catch (java.io.IOException e) {
        throw new AssertionError(e);
      }
      pane.close();
      pane.close();

      VideoCallDialog vidIn = new VideoCallDialog(null, "Binh", 2, "An", 1, true, actions);
      vidIn.showInCallButtons();
      vidIn.setConnected();
      vidIn.close();
      vidIn.close();

      VideoCallDialog vidOut = new VideoCallDialog(null, "Binh", 2, "An", 1, false, actions);
      vidOut.setRinging();
      assertFalse(vidOut.isCameraOff());
      vidOut.close();
      vidOut.close();
    });
  }

  /** Nạp dữ liệu mẫu: 4 hội thoại, bong bóng đủ loại; chụp PNG vào target/ui-preview để xem bằng mắt (không cần Server). */
  @Test
  void sampleData_rendersConversationsBubblesAndSnapshot() throws Exception {
    java.nio.file.Path png = java.nio.file.Path.of(ChatLayoutSmokeTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).resolve("..").resolve("ui-preview").resolve("chat.png").normalize(); // client/target/ui-preview
    onFx(() -> {
      try {
        ChatPreviewProbe.Result r = ChatPreviewProbe.render(png);
        assertEquals(4, r.rows(), "chỉ 4 hàng hội thoại — không còn ô rỗng thừa ở đáy cột 2");
        assertTrue(r.bubbleRows() >= 8, "đủ bong bóng: " + r.bubbleRows());
        assertEquals(2, r.dateDividers(), "Hôm qua + Hôm nay");
        assertEquals(1, r.statePills(), "nhãn trạng thái chỉ ở tin cuối của mình");
        assertTrue(r.thinBars() >= 1, "bong bóng ghi âm dùng thanh tiến trình mảnh");
        assertEquals(2, r.callHeaderBtns(), "có 2 nút Gọi thoại và Video Call có viền");
        assertTrue(r.senderNames() >= 3, "tin đối phương P2P phải hiện tên người gửi");
        assertTrue(r.senderNamesMine() >= 3, "tin của mình P2P phải hiện tên Bạn");
      } catch (java.io.IOException e) {
        throw new AssertionError(e);
      }
    });
    assertTrue(java.nio.file.Files.size(png) > 10_000, "ảnh chụp giao diện đã được ghi");
  }

  /** Cửa sổ xem trước chia sẻ màn hình (PiP): dựng đầy đủ + thu gọn, ảnh chụp ghi vào target/ui-preview. */
  @Test
  void selfPreviewStage_fullAndCompact() throws Exception {
    java.nio.file.Path dir = java.nio.file.Path.of(ChatLayoutSmokeTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()).resolve("..").resolve("ui-preview").normalize();
    for (boolean compact : new boolean[] {false, true}) {
      java.nio.file.Path png = dir.resolve(compact ? "pip-compact.png" : "pip-full.png");
      onFx(() -> {
        try {
          ChatPreviewProbe.pipStart(compact);
        } catch (java.io.IOException e) {
          throw new AssertionError(e);
        }
      });
      onFx(() -> {
        try {
          assertEquals(compact, ChatPreviewProbe.pipSnapshot(png));
        } catch (java.io.IOException e) {
          throw new AssertionError(e);
        }
      });
      assertTrue(java.nio.file.Files.size(png) > 2_000);
    }
  }

  @Test
  void threeColumnLayout_tabsAndFriendPushes() throws Exception {
    onFx(() -> {
      ClientApp app = new ClientApp();
      ChatMainController ui = new ChatMainController(app);
      BorderPane root = (BorderPane) ui.view(new ClientApp.UserInfo(1, "an", "An", System.currentTimeMillis(), "an@gmail.com"));
      Scene scene = new Scene(root, 1200, 720);
      scene.getStylesheets().add(ChatLayoutSmokeTest.class.getResource("/zalochat.css").toExternalForm());
      root.applyCss();
      root.layout();

      // cột 1 (nav ~64px) | cột 2 (300px) + cột 3 (khung chat)
      assertEquals(64, root.getLeft().prefWidth(-1), 0.5);
      assertNotNull(root.lookup(".nav-avatar"));
      assertEquals(4, root.lookupAll(".nav-btn").size(), "3 tab + Đăng xuất");
      Node center = root.getCenter();
      assertNotNull(root.lookup(".side-panel"));
      assertNotNull(root.lookup(".chat-pane"));
      assertTrue(root.lookup(".contacts-scroll") != null && !root.lookup(".contacts-scroll").isVisible(), "mặc định: tab Tin nhắn");

      nav(root, 1).fire(); // Danh bạ
      assertTrue(root.lookup(".contacts-scroll").isVisible());
      assertSame(center, root.getCenter());
      nav(root, 2).fire(); // Mạng LAN (UDP) thay khung chính, vẫn giữ thanh điều hướng
      assertNotSame(center, root.getCenter());
      assertNotNull(root.getLeft());
      nav(root, 0).fire(); // quay lại Tin nhắn
      assertSame(center, root.getCenter());
      assertFalse(root.lookup(".contacts-scroll").isVisible());

      // push kết bạn (xử lý trên FX thread, mạng lỗi chỉ hiện toast)
      Map<String, Object> incoming = new HashMap<>();
      incoming.put("userId", 2L);
      incoming.put("username", "binh");
      incoming.put("displayName", "Binh");
      incoming.put("avatarUrl", null);
      incoming.put("createdAt", 1L);
      ui.onPush(Packet.of(null, PacketType.FRIEND_REQUEST_INCOMING, incoming));
      incoming.put("relation", "ACCEPTED");
      ui.onPush(Packet.of(null, PacketType.FRIEND_STATUS_UPDATED, incoming));
      root.applyCss();
      root.layout();
      ui.dispose();
      ui.dispose();
    });
  }
}
