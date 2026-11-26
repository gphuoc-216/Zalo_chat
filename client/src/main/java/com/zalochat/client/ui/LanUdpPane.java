package com.zalochat.client.ui;

import com.zalochat.client.network.UdpLanDiscovery;
import com.zalochat.client.network.UdpMulticastRoom;
import com.zalochat.client.network.UdpP2pChat;
import com.zalochat.shared.util.TimeUtil;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chế độ "Mạng LAN (UDP)" (Chương 8, 9, 10) — chạy độc lập với Server: quét peer bằng Broadcast, chat P2P Unicast, phòng Multicast.
 * Mở socket / join nhóm đều ở luồng nền; mọi cập nhật giao diện qua Platform.runLater. {@link #close()} đóng sạch mọi socket.
 */
public final class LanUdpPane {

  private static final Logger log = LoggerFactory.getLogger(LanUdpPane.class);
  private static final Pattern HOST_PORT = Pattern.compile("(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{1,5})");

  private final String username;
  private final Runnable onBack;
  private final ZoneId zone = ZoneId.systemDefault();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final ExecutorService exec =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "lan-udp-ui");
            t.setDaemon(true);
            return t;
          });
  private final UdpMulticastRoom room;
  private volatile UdpLanDiscovery discovery;
  private volatile UdpP2pChat p2p;
  private BorderPane root;

  // quét peer
  private final Label portLabel = new Label("Cổng UDP của bạn: đang mở...");
  private final Label scanStatus = new Label();
  private final Button scanBtn = new Button("Tìm bạn quanh đây (LAN)");
  private final ListView<UdpLanDiscovery.Peer> peers = new ListView<>();
  private final TextField manual = new TextField();
  private final Label manualErr = new Label();

  // chat P2P
  private final Label peerTitle = new Label("Chọn một peer để nhắn tin trực tiếp");
  private final Map<String, VBox> p2pLogs = new HashMap<>();
  private final ScrollPane p2pScroll = new ScrollPane();
  private final TextField p2pInput = new TextField();
  private final Button p2pSend = new Button("Gửi");
  private UdpLanDiscovery.Peer selected;

  // multicast
  private final TextField groupField = new TextField(UdpMulticastRoom.DEFAULT_GROUP);
  private final TextField portField = new TextField(String.valueOf(UdpMulticastRoom.DEFAULT_PORT));
  private final Button joinBtn = new Button("Tham gia nhóm");
  private final Label roomStatus = new Label("Chưa tham gia nhóm");
  private final VBox roomLog = new VBox(4);
  private final ScrollPane roomScroll = new ScrollPane(roomLog);
  private final TextField roomInput = new TextField();
  private final Button roomSend = new Button("Gửi");

  public LanUdpPane(String username, Runnable onBack) {
    this.username = username;
    this.onBack = onBack;
    this.room = new UdpMulticastRoom(username, in -> Platform.runLater(() -> onRoomMessage(in)));
  }

  // ----------------------------------------------------------------- build

  public Node view() {
    if (root != null) return root;
    Button back = new Button("← Về chat qua Server");
    back.getStyleClass().add("link-btn");
    back.setOnAction(e -> onBack.run());
    Label title = new Label("Mạng LAN (UDP)");
    title.getStyleClass().add("chat-title");
    Label badge = new Label("LAN UDP Mode (Best-effort)");
    badge.getStyleClass().add("lan-badge");
    badge.setTooltip(new javafx.scene.control.Tooltip("UDP không đảm bảo giao tin: có thể mất hoặc đảo thứ tự, không có lịch sử."));
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    HBox header = new HBox(12, back, title, sp, badge);
    header.setAlignment(Pos.CENTER_LEFT);
    header.getStyleClass().add("chat-header");

    TabPane tabs = new TabPane(new Tab("Chat P2P (UDP Unicast)", buildP2p()), new Tab("Phòng nhóm (UDP Multicast)", buildRoom()));
    tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);

    root = new BorderPane();
    root.getStyleClass().add("chat-pane");
    root.setTop(header);
    root.setLeft(buildScan());
    root.setCenter(tabs);
    startNetwork();
    return root;
  }

  private Node buildScan() {
    portLabel.getStyleClass().add("me-name");
    scanStatus.getStyleClass().add("subtitle");
    scanStatus.setWrapText(true);
    scanBtn.getStyleClass().add("primary-small");
    scanBtn.setMaxWidth(Double.MAX_VALUE);
    scanBtn.setDisable(true);
    scanBtn.setOnAction(e -> scan());
    peers.setPlaceholder(new Label("Chưa tìm thấy peer nào"));
    peers.getStyleClass().add("conv-list");
    peers.setCellFactory(lv -> new ListCell<>() {
      @Override
      protected void updateItem(UdpLanDiscovery.Peer p, boolean empty) {
        super.updateItem(p, empty);
        setText(empty || p == null ? null : p.username() + "   " + p.hostPort());
      }
    });
    peers.getSelectionModel().selectedItemProperty().addListener((o, a, p) -> select(p));
    VBox.setVgrow(peers, Priority.ALWAYS);
    manual.setPromptText("Nhập tay IP:Port (vd. 127.0.0.1:6001)");
    manual.setOnAction(e -> addManual());
    Button add = new Button("Thêm");
    add.setOnAction(e -> addManual());
    HBox manualRow = new HBox(6, manual, add);
    HBox.setHgrow(manual, Priority.ALWAYS);
    manualErr.getStyleClass().add("error");
    manualErr.managedProperty().bind(manualErr.visibleProperty());
    manualErr.visibleProperty().bind(manualErr.textProperty().isNotEmpty());
    VBox box = new VBox(10, portLabel, scanBtn, scanStatus, peers, manualRow, manualErr);
    box.getStyleClass().add("side-panel");
    box.setPrefWidth(300);
    box.setMinWidth(300);
    return box;
  }

  private Node buildP2p() {
    peerTitle.getStyleClass().add("chat-title");
    Label hint = new Label("Tin nhắn đi thẳng tới máy đối phương, không qua Server và không được lưu lại.");
    hint.getStyleClass().add("subtitle");
    p2pScroll.setFitToWidth(true);
    p2pScroll.getStyleClass().add("msg-area");
    VBox.setVgrow(p2pScroll, Priority.ALWAYS);
    p2pInput.setPromptText("Nhập tin nhắn UDP...");
    HBox.setHgrow(p2pInput, Priority.ALWAYS);
    p2pInput.setOnAction(e -> sendP2p());
    p2pSend.getStyleClass().add("primary-small");
    p2pSend.setOnAction(e -> sendP2p());
    p2pInput.setDisable(true);
    p2pSend.setDisable(true);
    HBox bar = new HBox(8, p2pInput, p2pSend);
    bar.getStyleClass().add("input-bar");
    VBox box = new VBox(6, new VBox(2, peerTitle, hint), p2pScroll, bar);
    box.setPadding(new Insets(10));
    return box;
  }

  private Node buildRoom() {
    groupField.setPrefWidth(130);
    portField.setPrefWidth(70);
    joinBtn.getStyleClass().add("primary-small");
    joinBtn.setOnAction(e -> toggleRoom());
    HBox cfg = new HBox(8, new Label("Nhóm:"), groupField, new Label("Cổng:"), portField, joinBtn);
    cfg.setAlignment(Pos.CENTER_LEFT);
    roomStatus.getStyleClass().add("subtitle");
    roomStatus.setWrapText(true);
    roomLog.setPadding(new Insets(6));
    roomScroll.setFitToWidth(true);
    roomScroll.getStyleClass().add("msg-area");
    VBox.setVgrow(roomScroll, Priority.ALWAYS);
    roomInput.setPromptText("Nhắn cho cả nhóm (chỉ người đã tham gia nhận được)...");
    HBox.setHgrow(roomInput, Priority.ALWAYS);
    roomInput.setOnAction(e -> sendRoom());
    roomSend.getStyleClass().add("primary-small");
    roomSend.setOnAction(e -> sendRoom());
    roomInput.setDisable(true);
    roomSend.setDisable(true);
    HBox bar = new HBox(8, roomInput, roomSend);
    bar.getStyleClass().add("input-bar");
    VBox box = new VBox(8, cfg, roomStatus, roomScroll, bar);
    box.setPadding(new Insets(10));
    return box;
  }

  // ---------------------------------------------------------------- network

  /** Mở socket P2P (cổng trống trong 6000..6999) + discovery (7000) ở luồng nền. */
  private void startNetwork() {
    exec.execute(() -> {
      try {
        UdpP2pChat chat = UdpP2pChat.open(username, 0, in -> Platform.runLater(() -> onP2pMessage(in)));
        UdpLanDiscovery d = new UdpLanDiscovery(username, chat.localPort(), UdpLanDiscovery.DEFAULT_PORT, p -> Platform.runLater(() -> addPeer(p)));
        try {
          d.start();
        } catch (java.io.IOException e) {
          chat.close();
          throw e;
        }
        p2p = chat;
        discovery = d;
        if (closed.get()) { // pane bị đóng trong lúc đang mở socket
          d.close();
          chat.close();
          return;
        }
        Platform.runLater(() -> {
          portLabel.setText("Cổng UDP của bạn: " + chat.localPort());
          scanStatus.setText(d.statusText());
          scanBtn.setDisable(false);
        });
      } catch (java.io.IOException | RuntimeException e) {
        log.warn("Không mở được socket LAN UDP: {}", e.toString());
        Platform.runLater(() -> {
          portLabel.setText("Không mở được cổng UDP");
          scanStatus.setText("Lỗi: " + e.getMessage());
        });
      }
    });
  }

  private void scan() {
    UdpLanDiscovery d = discovery;
    if (d == null) return;
    scanBtn.setDisable(true); // cooldown 3 giây (server-less nên giới hạn ngay trên client)
    PauseTransition cd = new PauseTransition(Duration.millis(UdpLanDiscovery.SCAN_COOLDOWN_MS));
    cd.setOnFinished(e -> scanBtn.setDisable(false));
    cd.play();
    scanStatus.setText("Đang quét quanh đây...");
    exec.execute(() -> {
      try {
        boolean sent = d.scan();
        Platform.runLater(() -> scanStatus.setText(sent ? "Đã gửi lời gọi, chờ phản hồi... (" + d.statusText() + ")" : "Vui lòng chờ vài giây giữa 2 lần quét"));
      } catch (java.io.IOException e) {
        Platform.runLater(() -> scanStatus.setText("Không quét được: " + e.getMessage()));
      }
    });
  }

  private void addPeer(UdpLanDiscovery.Peer p) {
    for (UdpLanDiscovery.Peer x : peers.getItems()) {
      if (x.address().equals(p.address()) && x.port() == p.port()) return;
    }
    peers.getItems().add(p);
    scanStatus.setText("Tìm thấy " + p.username() + " (" + p.hostPort() + ")");
  }

  private void addManual() {
    Matcher m = HOST_PORT.matcher(manual.getText().trim());
    manualErr.setText("");
    if (!m.matches() || Integer.parseInt(m.group(2)) < 1 || Integer.parseInt(m.group(2)) > 65_535) {
      manualErr.setText("Nhập đúng dạng IP:Port, ví dụ 127.0.0.1:6001");
      return;
    }
    try {
      UdpLanDiscovery.Peer p = new UdpLanDiscovery.Peer("Peer " + m.group(0), InetAddress.getByName(m.group(1)), Integer.parseInt(m.group(2)));
      addPeer(p);
      peers.getSelectionModel().select(peers.getItems().size() - 1);
      manual.clear();
    } catch (java.net.UnknownHostException e) {
      manualErr.setText("Địa chỉ IP không hợp lệ");
    }
  }

  private static String key(InetAddress a, int port) {
    return a.getHostAddress() + ":" + port;
  }

  private VBox logOf(String key) {
    return p2pLogs.computeIfAbsent(key, k -> {
      VBox v = new VBox(4);
      v.setPadding(new Insets(6));
      return v;
    });
  }

  private void select(UdpLanDiscovery.Peer p) {
    selected = p;
    boolean on = p != null;
    p2pInput.setDisable(!on);
    p2pSend.setDisable(!on);
    peerTitle.setText(on ? "Chat trực tiếp với " + p.username() + " (" + p.hostPort() + ")" : "Chọn một peer để nhắn tin trực tiếp");
    p2pScroll.setContent(on ? logOf(key(p.address(), p.port())) : null);
  }

  private void sendP2p() {
    UdpP2pChat chat = p2p;
    UdpLanDiscovery.Peer p = selected;
    String text = p2pInput.getText().trim();
    if (chat == null || p == null || text.isEmpty()) return;
    p2pInput.clear();
    VBox log0 = logOf(key(p.address(), p.port()));
    log0.getChildren().add(line(TimeUtil.formatClock(System.currentTimeMillis(), zone) + "  Bạn: " + text, "bubble-text"));
    scrollDown(p2pScroll);
    chat.send(new InetSocketAddress(p.address(), p.port()), text).whenComplete((seq, err) -> {
      if (err != null) Platform.runLater(() -> log0.getChildren().add(line("⚠ Gửi không được: " + rootMessage(err), "lan-warn")));
    });
  }

  private void onP2pMessage(UdpP2pChat.Incoming in) {
    UdpLanDiscovery.Peer p = null;
    for (UdpLanDiscovery.Peer x : peers.getItems()) {
      if (x.address().equals(in.from().getAddress()) && x.port() == in.from().getPort()) p = x;
    }
    if (p == null) { // người lạ nhắn trước: thêm vào danh sách để trả lời được
      p = new UdpLanDiscovery.Peer(in.sender(), in.from().getAddress(), in.from().getPort());
      addPeer(p);
    }
    VBox v = logOf(key(p.address(), p.port()));
    if (in.lost() > 0) v.getChildren().add(line("⚠ Mất " + in.lost() + " gói tin trước tin này (UDP best-effort)", "lan-warn"));
    if (in.outOfOrder()) v.getChildren().add(line("⚠ Tin đến sai thứ tự hoặc bị trùng (seq=" + in.seq() + ")", "lan-warn"));
    String note = in.clockSkew() ? "  (đồng hồ máy gửi lệch hơn 60 giây — hiển thị theo giờ nhận)" : "";
    v.getChildren().add(line(TimeUtil.formatClock(in.displayTimeMs(), zone) + "  " + in.sender() + ": " + in.content() + note, "bubble-text"));
    if (selected == null) peers.getSelectionModel().select(p);
    else if (selected != p) scanStatus.setText("Tin mới từ " + in.sender());
    scrollDown(p2pScroll);
  }

  // -------------------------------------------------------------- multicast

  private void toggleRoom() {
    if (room.isJoined()) {
      joinBtn.setDisable(true);
      exec.execute(() -> {
        room.leave();
        Platform.runLater(() -> setJoined(false, "Đã rời nhóm"));
      });
      return;
    }
    String group = groupField.getText().trim();
    int port;
    try {
      port = Integer.parseInt(portField.getText().trim());
    } catch (NumberFormatException e) {
      roomStatus.setText("Cổng không hợp lệ");
      return;
    }
    joinBtn.setDisable(true);
    roomStatus.setText("Đang tham gia nhóm...");
    exec.execute(() -> {
      try {
        room.join(group, port);
        Platform.runLater(() -> setJoined(true, "Đã tham gia " + room.describe() + " (TTL=1, chỉ trong mạng LAN)"));
      } catch (java.io.IOException | IllegalArgumentException | IllegalStateException e) {
        Platform.runLater(() -> setJoined(false, e.getMessage()));
      }
    });
  }

  private void setJoined(boolean joined, String status) {
    joinBtn.setDisable(false);
    joinBtn.setText(joined ? "Rời nhóm" : "Tham gia nhóm");
    groupField.setDisable(joined);
    portField.setDisable(joined);
    roomInput.setDisable(!joined);
    roomSend.setDisable(!joined);
    roomStatus.setText(status);
  }

  private void sendRoom() {
    String text = roomInput.getText().trim();
    if (text.isEmpty() || !room.isJoined()) return;
    roomInput.clear();
    roomLog.getChildren().add(line(TimeUtil.formatClock(System.currentTimeMillis(), zone) + "  Bạn: " + text, "bubble-text"));
    scrollDown(roomScroll);
    room.send(text).whenComplete((v, err) -> {
      if (err != null) Platform.runLater(() -> roomLog.getChildren().add(line("⚠ Gửi không được: " + rootMessage(err) + ". Hãy dùng Group Chat TCP qua Server.", "lan-warn")));
    });
  }

  private void onRoomMessage(UdpMulticastRoom.Incoming in) {
    String note = in.clockSkew() ? "  (đồng hồ máy gửi lệch hơn 60 giây — hiển thị theo giờ nhận)" : "";
    roomLog.getChildren().add(line(TimeUtil.formatClock(in.displayTimeMs(), zone) + "  " + in.sender() + ": " + in.content() + note, "bubble-text"));
    scrollDown(roomScroll);
  }

  // ---------------------------------------------------------------- helpers

  private static Label line(String text, String style) {
    Label l = new Label(text);
    l.setWrapText(true);
    l.setMaxWidth(560);
    l.getStyleClass().add(style);
    return l;
  }

  private static void scrollDown(ScrollPane sp) {
    Platform.runLater(() -> sp.setVvalue(1.0));
  }

  private static String rootMessage(Throwable t) {
    while (t.getCause() != null) t = t.getCause();
    return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
  }

  /** Đóng sạch mọi socket (discovery, P2P, multicast leaveGroup + close) và luồng nền. An toàn khi gọi nhiều lần. */
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    UdpLanDiscovery d = discovery;
    UdpP2pChat c = p2p;
    if (d != null) d.close();
    if (c != null) c.close();
    room.close();
    exec.shutdownNow();
  }
}
