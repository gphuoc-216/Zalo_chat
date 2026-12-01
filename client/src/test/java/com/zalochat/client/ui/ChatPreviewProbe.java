package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.shared.util.JsonUtil;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.image.WritableImage;
import javax.imageio.ImageIO;

/** Cầu nối test → ChatMainController (package-private): dựng giao diện với dữ liệu mẫu (không cần Server) và chụp ra PNG để kiểm tra bằng mắt. */
public final class ChatPreviewProbe {

  private ChatPreviewProbe() {}

  /** Số hàng hội thoại trong danh sách + số ô còn lại sau khi nạp dữ liệu mẫu, để test chặn lại lỗi "ô rỗng xanh nhạt". */
  public record Result(int rows, int bubbleRows, int dateDividers, int statePills, int thinBars, int callHeaderBtns, int senderNames, int senderNamesMine) {}

  private static JsonNode json(String s) {
    try {
      return JsonUtil.MAPPER.readTree(s);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String msg(long id, long conv, long sender, String name, String type, String content, long t, String extra) {
    return "{\"messageId\":" + id + ",\"conversationId\":" + conv + ",\"sender\":{\"userId\":" + sender + ",\"username\":\"u" + sender + "\",\"displayName\":\"" + name
        + "\"},\"msgType\":\"" + type + "\",\"content\":\"" + content + "\",\"serverTimeMs\":" + t + (extra.isEmpty() ? "" : "," + extra) + "}";
  }

  private static String member(long id, String name, String status) {
    return "{\"userId\":" + id + ",\"username\":\"u" + id + "\",\"displayName\":\"" + name + "\",\"role\":\"MEMBER\",\"status\":\"" + status + "\"}";
  }

  private static ScreenShareSelfPreviewStage pip;

  /** Bước 1 (FX thread): dựng cửa sổ xem trước chia sẻ màn hình + đưa 1 khung JPEG mẫu vào (giải mã xảy ra ở lượt FX kế tiếp). */
  public static void pipStart(boolean compact) throws IOException {
    pip = new ScreenShareSelfPreviewStage(() -> { });
    BufferedImage img = new BufferedImage(1280, 720, BufferedImage.TYPE_INT_RGB);
    java.awt.Graphics2D g = img.createGraphics();
    g.setPaint(new java.awt.GradientPaint(0, 0, new java.awt.Color(30, 90, 220), 1280, 720, java.awt.Color.WHITE));
    g.fillRect(0, 0, 1280, 720);
    g.setColor(java.awt.Color.WHITE);
    g.setFont(new java.awt.Font("SansSerif", java.awt.Font.BOLD, 90));
    g.drawString("Slide PowerPoint", 160, 380);
    g.dispose();
    pip.offerFrame(com.zalochat.client.media.ScreenShareManager.encodeJpeg(img, 1280, 0.6f));
    pip.setCompact(compact);
  }

  /** Bước 2 (FX thread, sau bước 1): chụp scene của cửa sổ xem trước ra PNG; @return true nếu đang thu gọn. */
  public static boolean pipSnapshot(Path png) throws IOException {
    WritableImage img = pip.scene().snapshot(null);
    BufferedImage bi = new BufferedImage((int) img.getWidth(), (int) img.getHeight(), BufferedImage.TYPE_INT_ARGB);
    for (int y = 0; y < bi.getHeight(); y++) for (int x = 0; x < bi.getWidth(); x++) bi.setRGB(x, y, img.getPixelReader().getArgb(x, y));
    Files.createDirectories(png.getParent());
    ImageIO.write(bi, "png", png.toFile());
    boolean compact = pip.isCompact();
    pip.close();
    pip.close();
    return compact;
  }

  /** Dựng màn hình chat 1200x720 với dữ liệu mẫu, chụp ra {@code png} (nếu khác null). Gọi trên FX thread. */
  public static Result render(Path png) throws IOException {
    long now = System.currentTimeMillis();
    long min = 60_000L;
    ClientApp app = new ClientApp();
    ChatMainController ui = new ChatMainController(app);
    Parent root = ui.view(new ClientApp.UserInfo(1, "an", "An", now, "an@gmail.com"));
    Scene scene = new Scene(root, 1200, 1100); // đủ cao để thấy toàn bộ hội thoại mẫu trong ảnh chụp
    scene.getStylesheets().add(ChatPreviewProbe.class.getResource("/zalochat.css").toExternalForm());

    String last1 = msg(108, 1, 1, "An", "TEXT", "Đã gửi file demo rồi nhé", now - 2 * min, "\"state\":\"DELIVERED\"");
    String convs =
        "{\"conversations\":["
            + "{\"conversationId\":1,\"type\":\"P2P\",\"unreadCount\":0,\"updatedAt\":" + (now - 2 * min) + ",\"lastMessage\":" + last1 + ",\"members\":[" + member(1, "An", "ONLINE") + "," + member(2, "Trần Bình", "ONLINE") + "]},"
            + "{\"conversationId\":2,\"type\":\"GROUP\",\"name\":\"Nhóm Đồ án LTM\",\"unreadCount\":3,\"updatedAt\":" + (now - 9 * min) + ",\"lastMessage\":" + msg(201, 2, 3, "Lê Chi", "TEXT", "Mai nộp báo cáo lúc mấy giờ vậy mọi người?", now - 9 * min, "") + ",\"members\":[" + member(1, "An", "ONLINE") + "," + member(2, "Trần Bình", "ONLINE") + "," + member(3, "Lê Chi", "OFFLINE") + "]},"
            + "{\"conversationId\":3,\"type\":\"P2P\",\"unreadCount\":12,\"updatedAt\":" + (now - 70 * min) + ",\"lastMessage\":" + msg(301, 3, 4, "Phạm Dũng", "TEXT", "Tối nay đá bóng không bạn ơi, sân mới cực đẹp luôn nhé", now - 70 * min, "") + ",\"members\":[" + member(1, "An", "ONLINE") + "," + member(4, "Phạm Dũng", "OFFLINE") + "]},"
            + "{\"conversationId\":4,\"type\":\"P2P\",\"unreadCount\":0,\"updatedAt\":" + (now - 3000 * min) + ",\"lastMessage\":" + msg(401, 4, 1, "An", "TEXT", "Cảm ơn bạn nhiều", now - 3000 * min, "\"state\":\"READ\"") + ",\"members\":[" + member(1, "An", "ONLINE") + "," + member(5, "Ngô Hà", "OFFLINE") + "]}"
            + "]}";
    ui.applyConvList(json(convs));

    String history =
        "{\"hasMore\":false,\"nextCursorId\":null,\"messages\":["
            + msg(101, 1, 2, "Trần Bình", "TEXT", "Chào An, tối nay họp nhóm lúc 8h nhé", now - 1600 * min, "") + ","
            + msg(102, 1, 1, "An", "TEXT", "Ok bạn, mình sẽ có mặt", now - 1598 * min, "\"state\":\"READ\"") + ","
            + msg(103, 1, 2, "Trần Bình", "FILE", "", now - 12 * min,
                "\"attachment\":{\"attachmentId\":\"f1\",\"originalName\":\"bao-cao-LTM.pdf\",\"mimeType\":\"application/pdf\",\"fileSizeBytes\":2450120,\"sha256\":\"x\",\"hasThumbnail\":false}") + ","
            + msg(104, 1, 2, "Trần Bình", "SOUND", "", now - 11 * min,
                "\"attachment\":{\"attachmentId\":\"s1\",\"originalName\":\"voice.wav\",\"mimeType\":\"audio/wav\",\"fileSizeBytes\":384000,\"sha256\":\"x\",\"hasThumbnail\":false,\"durationMs\":12000}") + ","
            + msg(105, 1, 1, "An", "TEXT", "👍", now - 8 * min, "\"state\":\"READ\"") + ","
            + msg(106, 1, 2, "Trần Bình", "TEXT", "Mình làm xong phần Server rồi, giờ tới phần giao diện nhé", now - 6 * min,
                "\"reactions\":{\"❤️\":2,\"😂\":1},\"myReactions\":[\"❤️\"]") + ","
            + msg(107, 1, 1, "An", "VIDEO", "", now - 4 * min,
                "\"state\":\"READ\",\"attachment\":{\"attachmentId\":\"v1\",\"originalName\":\"demo.mp4\",\"mimeType\":\"video/mp4\",\"fileSizeBytes\":18450200,\"sha256\":\"x\",\"hasThumbnail\":false,\"durationMs\":45200}") + ","
            + last1
            + "]}";
    ui.openForPreview(1, json(history));

    root.applyCss();
    root.layout();
    root.applyCss();
    root.layout(); // lần 2: các ràng buộc theo bề rộng khung chat (bong bóng tối đa 65%) cần kích thước đã có

    Result res =
        new Result(
            root.lookupAll(".conv-list .conv-name").size(), // mỗi hàng hội thoại có đúng 1 nhãn tên; ô rỗng không có
            root.lookupAll(".bubble").size(),
            root.lookupAll(".date-divider").size(),
            root.lookupAll(".state-pill").size(),
            root.lookupAll(".thin-track").size(),
            root.lookupAll(".call-header-btn").size(),
            root.lookupAll(".sender-name").size(),
            root.lookupAll(".sender-name-mine").size());
    if (png != null) {
      WritableImage img = scene.snapshot(null);
      BufferedImage bi = new BufferedImage((int) img.getWidth(), (int) img.getHeight(), BufferedImage.TYPE_INT_ARGB);
      for (int y = 0; y < bi.getHeight(); y++) for (int x = 0; x < bi.getWidth(); x++) bi.setRGB(x, y, img.getPixelReader().getArgb(x, y));
      Files.createDirectories(png.getParent());
      ImageIO.write(bi, "png", png.toFile());
    }
    ui.dispose();
    return res;
  }
}
