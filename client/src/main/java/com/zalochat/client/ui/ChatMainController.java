package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.client.media.AudioRecorder;
import com.zalochat.client.media.ClientMediaException;
import com.zalochat.client.media.MediaProbe;
import com.zalochat.client.network.TlsBinaryClient;
import com.zalochat.shared.util.HashUtil;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.TimeUtil;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Locale;
import javax.imageio.ImageIO;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.Image;
import javafx.scene.image.PixelReader;
import javafx.scene.input.Clipboard;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.paint.Color;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Popup;
import javafx.util.Duration;

/**
 * Giao diện chat 2 cột kiểu Zalo (F02, F03, F05, F06, F11, F12). Mọi I/O mạng chạy qua ClientApp.async (luồng nền),
 * mọi cập nhật UI chạy trên FX thread (kết quả async và onPush đều đã được ClientApp đưa về FX thread).
 */
public final class ChatMainController {

  private static final String[] REACTIONS = {"👍", "❤️", "😂", "😮", "😢", "😡"};
  private static final long GROUP_WINDOW_MS = 120_000; // gom tin cùng người gửi trong 2 phút
  private static final int PAGE = 30;

  // ------------------------------------------------------------ view models

  private static final class Msg {
    long id;
    long convId;
    long senderId;
    String senderName;
    String content;
    long timeMs;
    String type;
    Map<String, Integer> reactions = new LinkedHashMap<>();
    Set<String> mine = new HashSet<>();
    String state = "SENT"; // SENDING → SENT → DELIVERED → READ (chỉ có nghĩa với tin của mình)
    String clientMsgId;
    MediaBubbles.Item item; // tệp đính kèm (F04/F07/F08/F09)
    MediaBubbles.State up; // != null: tin tạm đang tải tệp lên

    static Msg from(JsonNode n) {
      Msg m = new Msg();
      m.id = n.get("messageId").asLong();
      m.convId = n.get("conversationId").asLong();
      m.senderId = n.path("sender").path("userId").asLong();
      m.senderName = n.path("sender").path("displayName").asText("?");
      m.content = n.path("content").asText("");
      m.timeMs = n.path("serverTimeMs").asLong();
      m.type = n.path("msgType").asText("TEXT");
      m.item = MediaBubbles.Item.parse(n.path("attachment"), m.type);
      m.state = n.path("state").asText("SENT");
      n.path("reactions").fields().forEachRemaining(e -> m.reactions.put(e.getKey(), e.getValue().asInt()));
      n.path("myReactions").forEach(e -> m.mine.add(e.asText()));
      return m;
    }
  }

  private static int rank(String state) {
    return switch (state) {
      case "SENDING" -> 0;
      case "SENT" -> 1;
      case "DELIVERED" -> 2;
      case "READ" -> 3;
      default -> 1;
    };
  }

  private static String stateLabel(String state) {
    return switch (state) {
      case "SENDING" -> "Đang gửi";
      case "DELIVERED" -> "Đã nhận";
      case "READ" -> "Đã xem";
      default -> "Đã gửi";
    };
  }

  private static final class Conv {
    long id; // 0 = hội thoại P2P nháp (chưa có tin nào)
    String type;
    String name;
    long unread;
    long updatedAt;
    Msg last;
    List<GroupModal.MemberInfo> members = new ArrayList<>();

    boolean isGroup() {
      return "GROUP".equals(type);
    }
  }

  // ------------------------------------------------------------------ state

  private final ClientApp app;
  private ClientApp.UserInfo me;
  private String myName;
  private long clockOffsetMs;
  private final ZoneId zone = ZoneId.systemDefault();
  private final Map<Long, String> names = new HashMap<>(); // userId → tên hiển thị mới nhất (F12)
  private final Map<Long, Conv> convs = new LinkedHashMap<>();
  private final ObservableList<Conv> convItems = FXCollections.observableArrayList();
  private Conv current;
  private final List<Msg> msgs = new ArrayList<>();
  private boolean hasMore;
  private Long nextCursor;
  private boolean viewingLatest = true;
  private long ignoreScrollUntilNanos; // dựng lại danh sách làm vvalue nhảy về 0 — không coi đó là người dùng cuộn lên
  private final AtomicBoolean isLoadingHistory = new AtomicBoolean(false);
  private final Map<Long, Boolean> online = new HashMap<>(); // userId → đang online (F10)
  private final Map<Long, Long> lastSeen = new HashMap<>(); // userId → lastSeenAt (epoch ms, giờ server)
  private final Map<Long, Map<Long, String>> typing = new HashMap<>(); // conversationId → (userId → tên) đang soạn tin
  private final Map<String, PauseTransition> typingTimers = new HashMap<>(); // "conv:user" → tự ẩn sau 5s
  private final Map<Long, Long> lastReadSent = new HashMap<>(); // conversationId → lastReadMessageId đã gửi
  private final PauseTransition typingStopTimer = new PauseTransition(Duration.seconds(3));
  private long lastTypingSentMs;
  private long typingConvId;
  private long pendingSeq;
  private boolean windowFocused = true;

  // ---------------------------------------------------------------- widgets

  private final ListView<Conv> convList = new ListView<>(convItems);
  private final ListView<JsonNode> userResults = new ListView<>();
  private final TextField userSearch = new TextField();
  private final Label meName = new Label();
  private final Label title = new Label("Chọn một hội thoại để bắt đầu");
  private final Label subtitle = new Label();
  private final Button manageBtn = new Button("👥");
  private final TextField historySearch = new TextField();
  private final ListView<JsonNode> searchResults = new ListView<>();
  private final Button latestBtn = new Button("↓ Về tin mới nhất");
  private final VBox msgBox = new VBox(2);
  private final ScrollPane scroll = new ScrollPane(msgBox);
  private final TextField input = new TextField();
  private final Button sendBtn = new Button("Gửi");
  private final Button emojiBtn = new Button("😊");
  private final Label notice = ClientApp.message("notice");
  private final PauseTransition noticeTimer = new PauseTransition(Duration.seconds(4));
  private Popup emojiPopup;
  private final Label connBar = new Label("Mất kết nối - Đang kết nối lại...");
  private final Label typingLabel = new Label();
  private final Button fileBtn = new Button("📎");
  private final Button imageBtn = new Button("🖼");
  private final Button videoBtn = new Button("🎬");
  private final Button soundBtn = new Button("🎵");
  private final Button micBtn = new Button("🎤");
  private final HBox recBar = new HBox(10);
  private final Label recTime = new Label("00:00");
  private final Canvas recWave = new Canvas(220, 34);
  private final ArrayDeque<Double> recLevels = new ArrayDeque<>();
  private final AudioRecorder recorder = new AudioRecorder();
  private final MediaBubbles media;
  private HBox inputBar;
  private Parent rootView;
  private BorderPane rootPane;
  private Node sidebarNode;
  private Node chatPaneNode;
  private volatile LanUdpPane lan;
  private Timeline recTimer;
  private long recStartNanos;
  private boolean recording;

  public ChatMainController(ClientApp app) {
    this.app = app;
    this.media = new MediaBubbles(app, this::window);
  }

  private Window window() {
    return rootView == null || rootView.getScene() == null ? null : rootView.getScene().getWindow();
  }

  private long serverNow() {
    return System.currentTimeMillis() + clockOffsetMs;
  }

  // --------------------------------------------------------------- building

  public Parent view(ClientApp.UserInfo user) {
    this.me = user;
    this.myName = user.displayName();
    this.clockOffsetMs = user.serverTimeMs() - System.currentTimeMillis(); // F11: bù lệch đồng hồ
    names.put(user.userId(), myName);

    BorderPane root = new BorderPane();
    rootView = root;
    rootPane = root;
    root.getStyleClass().add("chat-root");
    sidebarNode = buildSidebar();
    chatPaneNode = buildChatPane();
    root.setLeft(sidebarNode);
    root.setCenter(chatPaneNode);
    connBar.getStyleClass().add("conn-bar");
    connBar.setMaxWidth(Double.MAX_VALUE);
    connBar.setVisible(false);
    connBar.managedProperty().bind(connBar.visibleProperty());
    root.setTop(connBar);
    setChatEnabled(false);
    typingStopTimer.setOnFinished(e -> stopTyping());
    root.sceneProperty().addListener((o, a, scene) -> {
      if (scene == null) return;
      scene.windowProperty().addListener((o2, w0, w) -> hookFocus(w));
      if (scene.getWindow() != null) hookFocus(scene.getWindow());
    });

    Timeline tick = new Timeline(new KeyFrame(Duration.seconds(30), e -> convList.refresh())); // làm mới "5 phút", "Hôm qua"...
    tick.setCycleCount(Timeline.INDEFINITE);
    tick.play();
    noticeTimer.setOnFinished(e -> notice.setText(""));
    refreshConvs();
    return root;
  }

  private Node buildSidebar() {
    Label avatarHolder = new Label();
    avatarHolder.setGraphic(Avatars.create(myName, me.userId(), 40));
    meName.setText(myName);
    meName.getStyleClass().add("me-name");
    Button editName = new Button("✎");
    editName.getStyleClass().add("icon-btn");
    editName.setTooltip(new Tooltip("Đổi tên hiển thị"));
    editName.setOnAction(e -> editProfile(avatarHolder));
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    Button newGroup = new Button("＋👥");
    newGroup.getStyleClass().add("icon-btn");
    newGroup.setTooltip(new Tooltip("Tạo nhóm"));
    newGroup.setOnAction(e -> GroupModal.showCreate(app, newGroup.getScene().getWindow(), this::refreshConvs));
    HBox top = new HBox(8, avatarHolder, meName, sp, editName, newGroup);
    top.setAlignment(Pos.CENTER_LEFT);
    top.getStyleClass().add("side-top");

    userSearch.setPromptText("Tìm bạn để nhắn tin...");
    PauseTransition debounce = new PauseTransition(Duration.millis(300));
    userSearch.textProperty().addListener((o, a, b) -> debounce.playFromStart());
    debounce.setOnFinished(e -> searchUsers());

    convList.setCellFactory(lv -> new ConvCell());
    convList.getStyleClass().add("conv-list");
    userResults.setCellFactory(
        lv -> new ListCell<>() {
          @Override
          protected void updateItem(JsonNode u, boolean empty) {
            super.updateItem(u, empty);
            if (empty || u == null) {
              setGraphic(null);
              setText(null);
              return;
            }
            Label l = new Label(u.get("displayName").asText() + "  (@" + u.get("username").asText() + ")");
            HBox row = new HBox(10, Avatars.create(u.get("displayName").asText(), u.get("userId").asLong(), 36), l);
            row.setAlignment(Pos.CENTER_LEFT);
            setGraphic(row);
            setOnMouseClicked(ev -> startChatWith(u));
          }
        });
    userResults.getStyleClass().add("conv-list");
    userResults.setVisible(false);
    userResults.managedProperty().bind(userResults.visibleProperty());

    Button logout = new Button("Đăng xuất");
    logout.getStyleClass().add("logout-light");
    logout.setMaxWidth(Double.MAX_VALUE);
    logout.setOnAction(e -> app.logout());

    VBox lists = new VBox(convList, userResults);
    VBox.setVgrow(convList, Priority.ALWAYS);
    VBox.setVgrow(userResults, Priority.ALWAYS);
    VBox.setVgrow(lists, Priority.ALWAYS);
    Button lanBtn = new Button("🌐 Mạng LAN (UDP)");
    lanBtn.getStyleClass().add("logout-light");
    lanBtn.setMaxWidth(Double.MAX_VALUE);
    lanBtn.setTooltip(new Tooltip("Chat trực tiếp trong mạng LAN không qua Server: quét peer, UDP P2P, phòng Multicast"));
    lanBtn.setOnAction(e -> openLan());
    VBox side = new VBox(10, top, userSearch, lists, lanBtn, logout);
    side.getStyleClass().add("side-panel");
    side.setPrefWidth(320);
    side.setMinWidth(320);
    return side;
  }

  private Node buildChatPane() {
    title.getStyleClass().add("chat-title");
    subtitle.getStyleClass().add("subtitle");
    VBox titles = new VBox(2, title, subtitle);
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    historySearch.setPromptText("Tìm tin nhắn...");
    historySearch.setPrefWidth(190);
    historySearch.setOnAction(e -> searchHistory());
    manageBtn.getStyleClass().add("icon-btn");
    manageBtn.setTooltip(new Tooltip("Thành viên / Rời nhóm"));
    manageBtn.setOnAction(e -> manageGroup());
    manageBtn.managedProperty().bind(manageBtn.visibleProperty());
    HBox header = new HBox(10, titles, sp, historySearch, manageBtn);
    header.setAlignment(Pos.CENTER_LEFT);
    header.getStyleClass().add("chat-header");

    searchResults.setPrefHeight(160);
    searchResults.setVisible(false);
    searchResults.managedProperty().bind(searchResults.visibleProperty());
    searchResults.setCellFactory(
        lv -> new ListCell<>() {
          @Override
          protected void updateItem(JsonNode r, boolean empty) {
            super.updateItem(r, empty);
            setText(empty || r == null ? null : TimeUtil.formatFull(r.get("serverTimeMs").asLong(), zone) + "  —  " + r.get("snippet").asText());
            setOnMouseClicked(ev -> {
              if (r != null) jumpTo(r.get("messageId").asLong());
            });
          }
        });
    latestBtn.getStyleClass().add("link-btn");
    latestBtn.setVisible(false);
    latestBtn.managedProperty().bind(latestBtn.visibleProperty());
    latestBtn.setOnAction(e -> loadPage(null, true));

    msgBox.setPadding(new Insets(10, 14, 10, 14));
    scroll.setFitToWidth(true);
    scroll.getStyleClass().add("msg-area");
    scroll.vvalueProperty().addListener((o, a, v) -> {
      if (v.doubleValue() <= 0.01 && System.nanoTime() > ignoreScrollUntilNanos) loadOlder(); // cuộn lên đầu → tải thêm tin cũ (Cursor Pagination)
    });

    input.setPromptText("Nhập tin nhắn...");
    HBox.setHgrow(input, Priority.ALWAYS);
    input.setOnAction(e -> sendMessage());
    sendBtn.getStyleClass().add("primary-small");
    sendBtn.setOnAction(e -> sendMessage());
    emojiBtn.getStyleClass().add("icon-btn");
    emojiBtn.setOnAction(e -> toggleEmojiPicker());
    for (Button b : new Button[] {fileBtn, imageBtn, videoBtn, soundBtn, micBtn}) b.getStyleClass().add("icon-btn");
    fileBtn.setTooltip(new Tooltip("Gửi tệp (tối đa 50 MB)"));
    imageBtn.setTooltip(new Tooltip("Gửi ảnh (hoặc dán Ctrl+V)"));
    videoBtn.setTooltip(new Tooltip("Gửi video .mp4 (tối đa 100 MB)"));
    soundBtn.setTooltip(new Tooltip("Gửi âm thanh .wav / .mp3"));
    micBtn.setTooltip(new Tooltip("Ghi âm tin nhắn thoại"));
    fileBtn.setOnAction(e -> pick("Chọn tệp", "FILE", null));
    imageBtn.setOnAction(e -> pick("Chọn ảnh", "IMAGE", new FileChooser.ExtensionFilter("Ảnh", "*.png", "*.jpg", "*.jpeg", "*.gif", "*.webp")));
    videoBtn.setOnAction(e -> pick("Chọn video", "VIDEO", new FileChooser.ExtensionFilter("Video MP4", "*.mp4")));
    soundBtn.setOnAction(e -> pick("Chọn âm thanh", "SOUND", new FileChooser.ExtensionFilter("Âm thanh", "*.wav", "*.mp3")));
    micBtn.setOnAction(e -> startRecording());
    input.addEventFilter(KeyEvent.KEY_PRESSED, this::onPasteKey);
    HBox bar = new HBox(6, fileBtn, imageBtn, videoBtn, soundBtn, micBtn, emojiBtn, input, sendBtn);
    bar.setAlignment(Pos.CENTER);
    bar.getStyleClass().add("input-bar");
    bar.managedProperty().bind(bar.visibleProperty());
    inputBar = bar;
    buildRecBar();

    typingLabel.getStyleClass().add("typing-label");
    typingLabel.managedProperty().bind(typingLabel.visibleProperty());
    typingLabel.visibleProperty().bind(typingLabel.textProperty().isNotEmpty());
    input.textProperty().addListener((o, a, t) -> onTyping(t));

    VBox top = new VBox(header, notice, searchResults, latestBtn);
    BorderPane pane = new BorderPane();
    pane.setTop(top);
    pane.setCenter(scroll);
    pane.setBottom(new VBox(typingLabel, bar, recBar));
    pane.getStyleClass().add("chat-pane");
    return pane;
  }

  /** Chuyển sang chế độ "Mạng LAN (UDP)"; các socket UDP chỉ mở khi vào lần đầu và đóng ở {@link #dispose()}. */
  private void openLan() {
    if (lan == null) lan = new LanUdpPane(me.username(), this::closeLan);
    rootPane.setLeft(null);
    rootPane.setCenter(lan.view());
  }

  private void closeLan() {
    rootPane.setLeft(sidebarNode);
    rootPane.setCenter(chatPaneNode);
  }

  /** Gọi khi rời màn hình chat (đăng xuất, bị đá, thoát app): đóng mọi socket UDP LAN, dừng ghi âm. Idempotent. */
  public void dispose() {
    if (lan != null) lan.close();
    if (recording) {
      recording = false;
      recorder.cancel();
    }
  }

  private void setChatEnabled(boolean on) {
    input.setDisable(!on);
    sendBtn.setDisable(!on);
    emojiBtn.setDisable(!on);
    for (Button b : new Button[] {fileBtn, imageBtn, videoBtn, soundBtn, micBtn}) b.setDisable(!on);
    historySearch.setDisable(!on);
    manageBtn.setVisible(on && current != null && current.isGroup());
  }

  // ---------------------------------------------------------- network helper

  private void call(PacketType type, Object payload, Consumer<Packet> ok, Runnable onError) {
    app.async(
        () -> app.request(type, payload),
        reply -> {
          if (reply.type() == PacketType.ERROR) {
            toast(ClientApp.errorMessage(reply));
            if (onError != null) onError.run();
          } else {
            ok.accept(reply);
          }
        },
        ex -> {
          toast(ClientApp.describe(ex));
          if (onError != null) onError.run();
        });
  }

  private void toast(String text) {
    notice.setText(text);
    noticeTimer.playFromStart();
  }

  // ----------------------------------------------------- conversation list

  private void refreshConvs() {
    call(
        PacketType.CONV_LIST_FETCH,
        Map.of(),
        reply -> {
          long currentId = current == null ? 0 : current.id;
          convs.clear();
          for (JsonNode n : reply.payload().path("conversations")) {
            Conv c = new Conv();
            c.id = n.get("conversationId").asLong();
            c.type = n.get("type").asText();
            c.name = n.path("name").asText(null);
            c.unread = n.path("unreadCount").asLong();
            c.updatedAt = n.path("updatedAt").asLong();
            JsonNode last = n.path("lastMessage");
            c.last = last.isObject() ? Msg.from(last) : null;
            for (JsonNode m : n.path("members")) {
              GroupModal.MemberInfo mi = new GroupModal.MemberInfo(m.get("userId").asLong(), m.get("username").asText(), m.get("displayName").asText(), m.path("role").asText("MEMBER"));
              c.members.add(mi);
              names.put(mi.userId(), mi.displayName());
              if (m.has("status")) online.put(mi.userId(), "ONLINE".equals(m.get("status").asText()));
              if (m.hasNonNull("lastSeenAt")) lastSeen.put(mi.userId(), m.get("lastSeenAt").asLong());
            }
            if (c.id == currentId) c.unread = 0; // đang mở: coi như đã đọc
            convs.put(c.id, c);
          }
          if (current != null && current.id != 0) {
            Conv fresh = convs.get(currentId);
            if (fresh == null) closeChat("Bạn không còn trong hội thoại này");
            else {
              current = fresh;
              updateHeader();
            }
          }
          resortConvs();
        },
        null);
  }

  private void resortConvs() {
    List<Conv> sorted = new ArrayList<>(convs.values());
    sorted.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
    convItems.setAll(sorted);
  }

  private String convTitle(Conv c) {
    if (c.isGroup()) return c.name == null ? "Nhóm" : c.name;
    for (GroupModal.MemberInfo m : c.members) {
      if (m.userId() != me.userId()) return names.getOrDefault(m.userId(), m.displayName());
    }
    return "Hội thoại";
  }

  private long convColorKey(Conv c) {
    if (c.isGroup()) return c.id;
    for (GroupModal.MemberInfo m : c.members) if (m.userId() != me.userId()) return m.userId();
    return c.id;
  }

  private final class ConvCell extends ListCell<Conv> {
    @Override
    protected void updateItem(Conv c, boolean empty) {
      super.updateItem(c, empty);
      if (empty || c == null) {
        setGraphic(null);
        return;
      }
      Label name = new Label(convTitle(c));
      name.getStyleClass().add("conv-name");
      String preview = c.last == null ? "" : (c.last.senderId == me.userId() ? "Bạn: " : (c.isGroup() ? names.getOrDefault(c.last.senderId, c.last.senderName) + ": " : "")) + previewOf(c.last);
      Label last = new Label(preview);
      last.getStyleClass().add("conv-last");
      last.setMaxWidth(190);
      Label time = new Label(c.last == null ? "" : TimeUtil.relative(c.last.timeMs, serverNow(), zone));
      time.getStyleClass().add("conv-time");
      VBox mid = new VBox(2, name, last);
      Region sp = new Region();
      HBox.setHgrow(sp, Priority.ALWAYS);
      VBox right = new VBox(4, time);
      right.setAlignment(Pos.TOP_RIGHT);
      if (c.unread > 0) {
        Label badge = new Label(c.unread > 99 ? "99+" : String.valueOf(c.unread));
        badge.getStyleClass().add("unread-badge");
        right.getChildren().add(badge);
      }
      Node avatar =
          c.isGroup()
              ? Avatars.create(convTitle(c), convColorKey(c), 44)
              : Avatars.withPresence(convTitle(c), convColorKey(c), 44, online.getOrDefault(peerId(c), false));
      if (!c.isGroup()) {
        Label pres = new Label(presenceText(peerId(c)));
        pres.getStyleClass().add("conv-presence");
        mid.getChildren().add(pres);
      }
      HBox row = new HBox(10, avatar, mid, sp, right);
      row.setAlignment(Pos.CENTER_LEFT);
      setGraphic(row);
      getStyleClass().remove("conv-selected");
      if (current != null && current.id == c.id && c.id != 0) getStyleClass().add("conv-selected");
      setOnMouseClicked(ev -> openConv(c));
    }
  }

  // ------------------------------------------------------------ user search

  private void searchUsers() {
    String kw = userSearch.getText().trim();
    if (kw.isEmpty()) {
      userResults.setVisible(false);
      convList.setVisible(true);
      return;
    }
    call(
        PacketType.USER_SEARCH,
        Map.of("keyword", kw),
        reply -> {
          if (userSearch.getText().trim().isEmpty()) return;
          List<JsonNode> users = new ArrayList<>();
          reply.payload().path("users").forEach(users::add);
          userResults.getItems().setAll(users);
          userResults.setVisible(true);
          convList.setVisible(false);
        },
        null);
  }

  private void startChatWith(JsonNode u) {
    long uid = u.get("userId").asLong();
    names.put(uid, u.get("displayName").asText());
    userSearch.clear();
    for (Conv c : convs.values()) {
      if (!c.isGroup() && c.members.stream().anyMatch(m -> m.userId() == uid)) {
        openConv(c);
        return;
      }
    }
    Conv draft = new Conv(); // chưa có tin → chưa có conversationId; server tạo khi gửi tin đầu tiên
    draft.id = 0;
    draft.type = "P2P";
    draft.members.add(new GroupModal.MemberInfo(me.userId(), me.username(), myName, "MEMBER"));
    draft.members.add(new GroupModal.MemberInfo(uid, u.get("username").asText(), u.get("displayName").asText(), "MEMBER"));
    openConv(draft);
  }

  // ---------------------------------------------------------- open / history

  private void openConv(Conv c) {
    stopTyping();
    if (recording) stopRecording(false);
    current = c;
    c.unread = 0;
    msgs.clear();
    hasMore = false;
    nextCursor = null;
    viewingLatest = true;
    searchResults.setVisible(false);
    latestBtn.setVisible(false);
    historySearch.clear();
    updateHeader();
    setChatEnabled(true);
    renderMessages(true, false);
    convList.refresh();
    refreshTypingLabel();
    if (c.id != 0) loadPage(null, true);
    input.requestFocus();
  }

  private void closeChat(String why) {
    current = null;
    msgs.clear();
    renderMessages(false, false);
    title.setText("Chọn một hội thoại để bắt đầu");
    subtitle.setText("");
    setChatEnabled(false);
    if (why != null) toast(why);
  }

  private void updateHeader() {
    if (current == null) return;
    title.setText(convTitle(current));
    subtitle.setText(current.isGroup() ? current.members.size() + " thành viên" : presenceText(peerId(current)));
    manageBtn.setVisible(current.isGroup());
  }

  /** Tải 1 trang. before = null → trang mới nhất (replace) ; ngược lại tải trang cũ hơn. */
  private void loadPage(Long before, boolean replace) {
    Conv conv = current;
    if (conv == null || conv.id == 0 || !isLoadingHistory.compareAndSet(false, true)) return;
    Map<String, Object> body = new HashMap<>();
    body.put("conversationId", conv.id);
    body.put("beforeMessageId", before);
    body.put("limit", PAGE);
    call(
        PacketType.HISTORY_FETCH,
        body,
        reply -> {
          isLoadingHistory.set(false);
          if (current != conv) return;
          JsonNode p = reply.payload();
          List<Msg> page = new ArrayList<>();
          p.path("messages").forEach(n -> page.add(Msg.from(n)));
          double oldHeight = msgBox.getHeight();
          double oldV = scroll.getVvalue();
          if (replace) msgs.clear();
          for (Msg m : page) insertMsg(m);
          hasMore = p.path("hasMore").asBoolean();
          nextCursor = p.path("nextCursorId").isNull() ? null : p.path("nextCursorId").asLong();
          if (replace) {
            viewingLatest = before == null;
            latestBtn.setVisible(!viewingLatest);
            renderMessages(true, false);
            markReadIfVisible();
          } else {
            renderMessages(false, true);
            restoreScroll(oldHeight, oldV);
          }
        },
        () -> isLoadingHistory.set(false));
  }

  private void loadOlder() {
    if (current != null && hasMore && nextCursor != null && !isLoadingHistory.get()) loadPage(nextCursor, false);
  }

  /** Giữ nguyên vị trí đang xem sau khi chèn tin cũ lên đầu. */
  private void restoreScroll(double oldHeight, double oldV) {
    Platform.runLater(
        () -> {
          msgBox.applyCss();
          msgBox.layout();
          double viewport = scroll.getViewportBounds().getHeight();
          double oldScrollable = Math.max(1, oldHeight - viewport);
          double newScrollable = Math.max(1, msgBox.getHeight() - viewport);
          double px = oldV * oldScrollable + (msgBox.getHeight() - oldHeight);
          scroll.setVvalue(Math.min(1, Math.max(0.02, px / newScrollable)));
        });
  }

  private void jumpTo(long messageId) {
    searchResults.setVisible(false);
    loadPage(messageId + 1, true); // trang kết thúc đúng tại tin được chọn
  }

  private void searchHistory() {
    String kw = historySearch.getText().trim();
    if (current == null || current.id == 0 || kw.isEmpty()) {
      searchResults.setVisible(false);
      return;
    }
    Map<String, Object> body = new HashMap<>();
    body.put("conversationId", current.id);
    body.put("keyword", kw);
    body.put("limit", 20);
    call(
        PacketType.HISTORY_SEARCH,
        body,
        reply -> {
          List<JsonNode> rs = new ArrayList<>();
          reply.payload().path("results").forEach(rs::add);
          if (rs.isEmpty()) toast("Không tìm thấy tin nhắn nào");
          searchResults.getItems().setAll(rs);
          searchResults.setVisible(!rs.isEmpty());
        },
        null);
  }

  // ---------------------------------------------------------------- sending

  private void sendMessage() {
    Conv conv = current;
    String text = EmojiText.convertShortcodes(input.getText().trim());
    if (conv == null || text.isEmpty()) return;
    input.clear();
    stopTyping();
    Msg pending = newPending(conv, "TEXT", text);
    insertMsg(pending);
    renderMessages(true, false);
    post(conv, pending, "TEXT", text, null, () -> {
      if (input.getText().isEmpty()) input.setText(text); // gửi lỗi: trả lại nội dung để thử lại
    });
  }

  /** Tin tạm hiển thị ngay với nhãn "Đang gửi"; được thay bằng tin thật khi có MSG_ACK. */
  private Msg newPending(Conv conv, String type, String text) {
    Msg m = new Msg();
    m.id = Long.MAX_VALUE / 2 + (++pendingSeq);
    m.convId = conv.id;
    m.senderId = me.userId();
    m.senderName = myName;
    m.content = text;
    m.timeMs = serverNow();
    m.type = type;
    m.state = "SENDING";
    m.clientMsgId = UUID.randomUUID().toString();
    return m;
  }

  /** Gửi P2P_MSG_SEND / GROUP_MSG_SEND cho tin tạm; ACK → thay bằng tin thật (giờ server). */
  private void post(Conv conv, Msg pending, String msgType, String text, String attachmentId, Runnable onFail) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("clientMsgId", pending.clientMsgId);
    body.put("msgType", msgType);
    body.put("content", text);
    body.put("attachmentId", attachmentId);
    PacketType type;
    if (conv.isGroup()) {
      type = PacketType.GROUP_MSG_SEND;
      body.put("conversationId", conv.id);
    } else {
      type = PacketType.P2P_MSG_SEND;
      body.put("receiverId", peerId(conv));
    }
    call(
        type,
        body,
        reply -> {
          JsonNode ack = reply.payload();
          Msg m = new Msg();
          m.id = ack.get("messageId").asLong();
          m.convId = ack.get("conversationId").asLong();
          m.senderId = me.userId();
          m.senderName = myName;
          m.content = text;
          m.timeMs = ack.get("serverTimeMs").asLong(); // giờ server, không phải giờ máy
          m.type = msgType;
          m.item = pending.item;
          m.state = ack.path("state").asText("SENT");
          m.clientMsgId = pending.clientMsgId;
          if (conv.id == 0) { // tin đầu tiên của P2P nháp
            conv.id = m.convId;
            convs.put(conv.id, conv);
          }
          conv.last = m;
          conv.updatedAt = m.timeMs;
          resortConvs();
          if (current == conv) {
            msgs.remove(pending);
            insertMsg(m);
            renderMessages(true, false);
          }
        },
        () -> {
          if (current == conv) {
            msgs.remove(pending);
            renderMessages(false, false);
          }
          if (onFail != null) onFail.run();
        });
  }

  // ------------------------------------------------------------- media (F04, F07, F08, F09)

  private void pick(String title, String type, FileChooser.ExtensionFilter filter) {
    FileChooser fc = new FileChooser();
    fc.setTitle(title);
    if (filter != null) fc.getExtensionFilters().add(filter);
    File f = fc.showOpenDialog(window());
    if (f != null) sendMedia(f.toPath(), type, null, false);
  }

  /** Chọn loại theo đuôi tệp (dùng khi dán tệp từ clipboard). */
  private void sendByExtension(Path file) {
    String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
    String type = n.matches(".*\\.(png|jpe?g|gif|webp)$") ? "IMAGE" : n.endsWith(".mp4") ? "VIDEO" : n.endsWith(".wav") || n.endsWith(".mp3") ? "SOUND" : "FILE";
    sendMedia(file, type, null, false);
  }

  private static String mimeOf(String name, String type) {
    String n = name.toLowerCase(Locale.ROOT);
    return switch (type) {
      case "IMAGE" -> n.endsWith(".png") ? "image/png" : n.endsWith(".gif") ? "image/gif" : n.endsWith(".webp") ? "image/webp" : "image/jpeg";
      case "VIDEO" -> "video/mp4";
      case "SOUND" -> n.endsWith(".mp3") ? "audio/mpeg" : "audio/wav";
      default -> "application/octet-stream";
    };
  }

  /**
   * Upload qua Port 5001 rồi gửi tin kèm attachmentId qua Port 5000. Băm SHA-256, MEDIA_INIT_UPLOAD và truyền tệp đều ở luồng nền;
   * trong lúc đó tin tạm hiện thẻ tiến trình % và nút Hủy. {@code deleteAfter}: tệp tạm (ghi âm, ảnh dán) được xóa sau khi xong.
   */
  private void sendMedia(Path file, String type, Integer knownDurationMs, boolean deleteAfter) {
    Conv conv = current;
    if (conv == null) return;
    // P2P nháp (chưa có conversationId): gửi receiverId, server tự tìm/tạo hội thoại; tin gửi theo receiverId nên khớp cùng hội thoại
    Long receiverId = conv.id == 0 ? peerId(conv) : null;
    String name = file.getFileName().toString();
    long size = file.toFile().length();
    String mime = mimeOf(name, type);
    MediaBubbles.State st = new MediaBubbles.State();
    st.status.set("Đang chuẩn bị...");
    Msg pending = newPending(conv, type, "");
    pending.up = st;
    pending.item = new MediaBubbles.Item(null, type, name, mime, size, "", false, knownDurationMs, null, null);
    insertMsg(pending);
    renderMessages(true, false);
    Runnable cleanup = () -> {
      if (deleteAfter) {
        app.executor().execute(() -> {
          try {
            Files.deleteIfExists(file);
          } catch (java.io.IOException ignored) {
            // tệp tạm — hệ điều hành sẽ dọn
          }
        });
      }
    };

    app.async(
        () -> {
          Integer dur = knownDurationMs;
          if (dur == null && "VIDEO".equals(type)) dur = MediaProbe.mp4DurationMs(file);
          if (dur == null && "SOUND".equals(type) && name.toLowerCase(Locale.ROOT).endsWith(".wav")) dur = MediaProbe.wavDurationMs(file);
          String sha;
          try (InputStream in = Files.newInputStream(file)) {
            sha = HashUtil.sha256Hex(in);
          }
          Map<String, Object> init = new java.util.HashMap<>();
          init.put("conversationId", receiverId == null ? conv.id : null);
          init.put("receiverId", receiverId);
          init.put("msgType", type);
          init.put("originalName", name);
          init.put("mimeType", mime);
          init.put("fileSizeBytes", size);
          init.put("sha256", sha);
          init.put("durationMs", dur);
          init.put("width", null);
          init.put("height", null);
          Packet g = app.request(PacketType.MEDIA_INIT_UPLOAD, init);
          if (g.type() != PacketType.MEDIA_UPLOAD_GRANTED) throw new ClientMediaException(g.payload().path("code").asText("ERR_SYS_500"), ClientApp.errorMessage(g));
          String attId = g.payload().get("attachmentId").asText();
          Platform.runLater(() -> st.status.set("0%"));
          TlsBinaryClient.UploadResult ur =
              app.media().upload(attId, file, (done, total) -> Platform.runLater(() -> {
                st.progress.set((double) done / total);
                st.status.set(done * 100 / total + "%");
              }), st.cancel);
          return new Object[] {attId, sha, dur, ur};
        },
        res -> {
          String attId = (String) res[0];
          TlsBinaryClient.UploadResult ur = (TlsBinaryClient.UploadResult) res[3];
          pending.item = new MediaBubbles.Item(attId, type, name, mime, size, (String) res[1], ur.hasThumbnail(), (Integer) res[2], ur.width(), ur.height());
          pending.up = null; // thẻ tiến trình → bong bóng thật (tin vẫn "Đang gửi" tới khi có ACK)
          renderMessages(false, false);
          post(conv, pending, type, "", attId, null);
          cleanup.run();
        },
        ex -> {
          msgs.remove(pending);
          if (current == conv) renderMessages(false, false);
          toast(MediaBubbles.errText(ex));
          cleanup.run();
        });
  }

  private static String previewOf(Msg m) {
    if (m.item == null) return m.content;
    return switch (m.type) {
      case "IMAGE" -> "[Hình ảnh]";
      case "VIDEO" -> "[Video]";
      case "SOUND" -> "[Tin nhắn thoại]";
      default -> "[Tệp] " + m.item.name();
    };
  }

  /** Ctrl+V: dán tệp (copy từ Explorer) hoặc ảnh (chụp màn hình...) từ clipboard. Có chữ thì để TextField tự xử lý. */
  private void onPasteKey(KeyEvent ev) {
    if (!ev.isShortcutDown() || ev.getCode() != KeyCode.V || current == null) return;
    Clipboard cb = Clipboard.getSystemClipboard();
    if (cb.hasFiles()) {
      ev.consume();
      for (File f : cb.getFiles()) sendByExtension(f.toPath());
    } else if (cb.hasImage() && !cb.hasString()) {
      ev.consume();
      pasteImage(cb.getImage());
    }
  }

  private void pasteImage(Image img) {
    app.async(
        () -> {
          int w = (int) img.getWidth();
          int h = (int) img.getHeight();
          PixelReader pr = img.getPixelReader();
          BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
          for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) bi.setRGB(x, y, pr.getArgb(x, y));
          Path tmp = Files.createTempFile("zalochat-paste-", ".png");
          ImageIO.write(bi, "png", tmp.toFile());
          return tmp;
        },
        tmp -> sendMedia(tmp, "IMAGE", null, true),
        ex -> toast("Không dán được ảnh: " + ClientApp.describe(ex)));
  }

  // ---- ghi âm (F09): đồng hồ giây + sóng âm theo biên độ RMS

  private void buildRecBar() {
    Label dot = new Label("●");
    dot.getStyleClass().add("rec-dot");
    recTime.getStyleClass().add("rec-time");
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    Button cancel = new Button("Hủy");
    cancel.setOnAction(e -> stopRecording(false));
    Button send = new Button("Gửi");
    send.getStyleClass().add("primary-small");
    send.setOnAction(e -> stopRecording(true));
    recBar.getChildren().setAll(dot, recTime, recWave, sp, cancel, send);
    recBar.setAlignment(Pos.CENTER_LEFT);
    recBar.getStyleClass().add("rec-bar");
    recBar.setVisible(false);
    recBar.managedProperty().bind(recBar.visibleProperty());
  }

  private void startRecording() {
    if (current == null || recording) return;
    if (current.id == 0) {
      toast("Hãy gửi một tin nhắn văn bản trước khi gửi tin nhắn thoại");
      return;
    }
    micBtn.setDisable(true);
    app.async(
        () -> {
          recorder.start(level -> Platform.runLater(() -> pushLevel(level)), () -> Platform.runLater(() -> stopRecording(true))); // mở micro ở luồng nền
          return Boolean.TRUE;
        },
        ok -> {
          micBtn.setDisable(current == null);
          recording = true;
          recLevels.clear();
          recStartNanos = System.nanoTime();
          recTime.setText("00:00");
          inputBar.setVisible(false);
          recBar.setVisible(true);
          recTimer = new Timeline(new KeyFrame(Duration.millis(200), e -> recTime.setText(MediaBubbles.mmss((System.nanoTime() - recStartNanos) / 1_000_000)))); // đồng hồ đếm giây
          recTimer.setCycleCount(Timeline.INDEFINITE);
          recTimer.play();
        },
        ex -> {
          micBtn.setDisable(current == null);
          toast(MediaBubbles.errText(ex)); // ERR_MEDIA_004: thông báo thân thiện, các chức năng khác vẫn dùng bình thường
        });
  }

  private void stopRecording(boolean send) {
    if (!recording) return;
    recording = false;
    if (recTimer != null) recTimer.stop();
    recBar.setVisible(false);
    inputBar.setVisible(true);
    if (!send) {
      app.executor().execute(recorder::cancel);
      return;
    }
    app.async(
        recorder::stop,
        res -> {
          if (res == null) toast("Ghi âm quá ngắn (dưới 0,5 giây) — đã hủy");
          else sendMedia(res.wavFile(), "SOUND", res.durationMs(), true);
        },
        ex -> toast(MediaBubbles.errText(ex)));
  }

  private void pushLevel(double level) {
    if (!recording) return;
    recLevels.addLast(level);
    while (recLevels.size() > 44) recLevels.removeFirst();
    GraphicsContext g = recWave.getGraphicsContext2D();
    g.clearRect(0, 0, recWave.getWidth(), recWave.getHeight());
    g.setFill(Color.web("#0068FF"));
    double x = 0;
    for (double v : recLevels) {
      double h = Math.max(3, v * recWave.getHeight());
      g.fillRoundRect(x, (recWave.getHeight() - h) / 2, 4, h, 3, 3);
      x += 5;
    }
  }

  private void toggleEmojiPicker() {
    if (emojiPopup != null && emojiPopup.isShowing()) {
      emojiPopup.hide();
      return;
    }
    emojiPopup = new Popup();
    emojiPopup.setAutoHide(true);
    emojiPopup.getContent().add(new EmojiPickerPane(e -> {
      input.appendText(e);
      input.requestFocus();
      input.positionCaret(input.getText().length());
    }));
    var b = emojiBtn.localToScreen(emojiBtn.getBoundsInLocal());
    emojiPopup.show(emojiBtn.getScene().getWindow(), b.getMinX(), b.getMinY() - 215);
  }

  // ----------------------------------------------------------------- pushes

  /** Gói đẩy từ server (đã ở FX thread). */
  public void onPush(Packet p) {
    JsonNode n = p.payload();
    switch (p.type()) {
      case P2P_MSG_RECEIVE, GROUP_MSG_RECEIVE -> {
        Msg m = Msg.from(n);
        app.fire(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", m.convId, "messageId", m.id)); // đã nhận → báo người gửi
        onIncoming(m);
      }
      case MSG_STATE_UPDATED -> applyState(n);
      case PRESENCE_UPDATE -> {
        long uid = n.get("userId").asLong();
        online.put(uid, "ONLINE".equals(n.get("status").asText()));
        lastSeen.put(uid, n.path("lastSeenAt").asLong());
        convList.refresh();
        updateHeader();
      }
      case TYPING_INDICATOR -> onTypingIndicator(n);
      case MSG_REACTION_UPDATED -> applyReaction(n);
      case GROUP_CREATED -> refreshConvs();
      case GROUP_MEMBER_UPDATED -> {
        if (n.path("targetUserId").asLong() == me.userId() && n.path("action").asText().equals("REMOVE")) toast("Bạn đã bị xóa khỏi một nhóm");
        refreshConvs();
      }
      case USER_PROFILE_UPDATED -> applyProfile(n);
      default -> { }
    }
  }

  private void onIncoming(Msg m) {
    names.put(m.senderId, m.senderName);
    Conv c = convs.get(m.convId);
    if (c == null) {
      refreshConvs(); // hội thoại mới (người lạ nhắn trước, vừa được thêm vào nhóm...)
      return;
    }
    c.last = m;
    c.updatedAt = m.timeMs;
    clearTyping(m.convId, m.senderId); // người gửi vừa gửi xong → hết "đang soạn tin"
    if (current == c && viewingLatest) {
      insertMsg(m);
      renderMessages(true, false);
      if (windowFocused) markReadIfVisible();
      else c.unread++; // cửa sổ không focus: chưa tính là đã xem
    } else {
      c.unread++;
    }
    resortConvs();
  }

  private void applyReaction(JsonNode n) {
    if (current == null || n.get("conversationId").asLong() != current.id) return;
    long id = n.get("messageId").asLong();
    for (Msg m : msgs) {
      if (m.id != id) continue;
      m.reactions.clear();
      n.path("summary").fields().forEachRemaining(e -> m.reactions.put(e.getKey(), e.getValue().asInt()));
      if (n.get("userId").asLong() == me.userId()) {
        String emoji = n.get("emojiCode").asText();
        if ("ADD".equals(n.get("action").asText())) m.mine.add(emoji);
        else m.mine.remove(emoji);
      }
      renderMessages(false, false);
      return;
    }
  }

  private void applyProfile(JsonNode n) {
    long uid = n.get("userId").asLong();
    String name = n.get("displayName").asText();
    names.put(uid, name);
    if (uid == me.userId()) {
      myName = name;
      meName.setText(name);
    }
    for (Conv c : convs.values()) {
      for (int i = 0; i < c.members.size(); i++) {
        GroupModal.MemberInfo m = c.members.get(i);
        if (m.userId() == uid) c.members.set(i, new GroupModal.MemberInfo(uid, m.username(), name, m.role()));
      }
    }
    updateHeader();
    convList.refresh();
    renderMessages(false, false);
  }

  private void editProfile(Node anchor) {
    TextInputDialog d = new TextInputDialog(myName);
    d.initOwner(anchor.getScene().getWindow());
    d.setTitle("Hồ sơ");
    d.setHeaderText("Đổi tên hiển thị (1-100 ký tự)");
    d.setContentText("Tên:");
    d.showAndWait().ifPresent(v -> {
      String name = v.trim();
      if (name.isEmpty() || name.equals(myName)) return;
      call(PacketType.PROFILE_UPDATE, Map.of("displayName", name), reply -> applyProfile(reply.payload()), null);
    });
  }

  private void manageGroup() {
    if (current == null || !current.isGroup()) return;
    GroupModal.showManage(app, manageBtn.getScene().getWindow(), current.id, convTitle(current), List.copyOf(current.members), me.userId(), this::refreshConvs);
  }

  // -------------------------------------------------------------- reactions

  private void toggleReaction(Msg m, String emoji) {
    call(PacketType.MSG_REACTION_TOGGLE, Map.of("conversationId", m.convId, "messageId", m.id, "emojiCode", emoji), reply -> applyReaction(reply.payload()), null);
  }

  // -------------------------------------------------------------- rendering

  /** Chèn theo messageId tăng dần, bỏ qua tin đã có (ACK và push có thể đến theo thứ tự bất kỳ). */
  private void insertMsg(Msg m) {
    int i = msgs.size();
    while (i > 0 && msgs.get(i - 1).id > m.id) i--;
    if (i > 0 && msgs.get(i - 1).id == m.id) return;
    msgs.add(i, m);
  }

  private void renderMessages(boolean toBottom, boolean keepScroll) {
    ignoreScrollUntilNanos = System.nanoTime() + 500_000_000L;
    msgBox.getChildren().clear();
    long now = serverNow();
    Msg prev = null;
    for (Msg m : msgs) {
      String day = TimeUtil.dateDivider(m.timeMs, now, zone);
      boolean newDay = prev == null || !TimeUtil.dateDivider(prev.timeMs, now, zone).equals(day);
      if (newDay) {
        Label d = new Label(day);
        d.getStyleClass().add("date-divider");
        HBox box = new HBox(d);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(8, 0, 4, 0));
        msgBox.getChildren().add(box);
      }
      boolean groupedWithPrev = !newDay && prev != null && prev.senderId == m.senderId && m.timeMs - prev.timeMs <= GROUP_WINDOW_MS && !"SYSTEM".equals(prev.type);
      msgBox.getChildren().add(buildRow(m, !groupedWithPrev));
      prev = m;
    }
    if (toBottom) Platform.runLater(() -> scroll.setVvalue(1.0));
  }

  private Node buildRow(Msg m, boolean header) {
    if ("SYSTEM".equals(m.type)) {
      Label l = new Label(m.content);
      l.getStyleClass().add("system-msg");
      HBox r = new HBox(l);
      r.setAlignment(Pos.CENTER);
      r.setPadding(new Insets(6, 0, 6, 0));
      return r;
    }
    boolean mineMsg = m.senderId == me.userId();
    boolean group = current != null && current.isGroup();
    String sender = names.getOrDefault(m.senderId, m.senderName);

    Node content;
    boolean big = false;
    if (m.up != null) {
      content = media.uploading(m.item, m.up, () -> m.up.cancel.set(true));
    } else if (m.item != null && m.item.id() != null) {
      content = media.build(m.item);
    } else {
      Label text = new Label(m.content);
      text.setWrapText(true);
      text.setMaxWidth(420);
      big = EmojiText.isEmojiOnly(m.content);
      text.getStyleClass().add(big ? "emoji-big" : "bubble-text");
      content = text;
    }
    Label time = new Label(TimeUtil.formatClock(m.timeMs, zone) + (mineMsg ? "  ·  " + stateLabel(m.state) : ""));
    time.getStyleClass().add("bubble-time");
    Tooltip tip = new Tooltip(TimeUtil.formatFull(m.timeMs, zone));
    Tooltip.install(time, tip);
    Tooltip.install(content, tip);

    VBox bubble = new VBox(2);
    bubble.getStyleClass().addAll("bubble", mineMsg ? "bubble-mine" : "bubble-other");
    if (big) bubble.getStyleClass().add("bubble-bare");
    if (m.item != null) bubble.getStyleClass().add("bubble-media");
    if (!mineMsg && group && header) {
      Label n = new Label(sender);
      n.getStyleClass().add("bubble-sender");
      bubble.getChildren().add(n);
    }
    bubble.getChildren().addAll(content, time);

    VBox col = new VBox(2, bubble);
    col.setAlignment(mineMsg ? Pos.TOP_RIGHT : Pos.TOP_LEFT);
    if (!m.reactions.isEmpty()) {
      HBox badges = new HBox(4);
      m.reactions.forEach(
          (emoji, count) -> {
            Label b = new Label(emoji + " " + count);
            b.getStyleClass().add("reaction-badge");
            if (m.mine.contains(emoji)) b.getStyleClass().add("reaction-mine");
            b.setOnMouseClicked(ev -> toggleReaction(m, emoji));
            badges.getChildren().add(b);
          });
      col.getChildren().add(badges);
    }

    ContextMenu menu = new ContextMenu();
    for (String e : REACTIONS) {
      MenuItem item = new MenuItem(e);
      item.setOnAction(ev -> toggleReaction(m, e));
      menu.getItems().add(item);
    }
    bubble.setOnContextMenuRequested(ev -> menu.show(bubble, ev.getScreenX(), ev.getScreenY()));

    HBox row = new HBox(8);
    row.setPadding(new Insets(header ? 6 : 0, 0, 0, 0));
    if (mineMsg) {
      Region sp = new Region();
      HBox.setHgrow(sp, Priority.ALWAYS);
      row.getChildren().addAll(sp, col);
    } else {
      Node avatar = header ? Avatars.create(sender, m.senderId, 34) : new StackPane();
      if (!header) ((StackPane) avatar).setPrefWidth(34);
      Region sp = new Region();
      HBox.setHgrow(sp, Priority.ALWAYS);
      row.getChildren().addAll(avatar, col, sp);
    }
    return row;
  }

  // ------------------------------------------------- presence / typing / receipts (F10)

  private long peerId(Conv c) {
    for (GroupModal.MemberInfo m : c.members) if (m.userId() != me.userId()) return m.userId();
    return 0;
  }

  private String presenceText(long userId) {
    if (online.getOrDefault(userId, false)) return "Đang hoạt động";
    Long seen = lastSeen.get(userId);
    if (seen == null) return "Ngoại tuyến";
    String rel = TimeUtil.relative(seen, serverNow(), zone);
    if (rel.equals("Vừa xong")) return "Vừa truy cập";
    return rel.contains("/") ? "Truy cập " + rel : "Truy cập " + rel + " trước";
  }

  private void hookFocus(javafx.stage.Window w) {
    windowFocused = w.isFocused();
    w.focusedProperty().addListener((o, a, focused) -> {
      windowFocused = focused;
      if (focused) markReadIfVisible();
    });
  }

  /** Gửi MSG_READ_RECEIPT khi đang mở đúng hội thoại, cửa sổ đang focus và có tin mới của người khác chưa báo. */
  private void markReadIfVisible() {
    Conv c = current;
    if (c == null || c.id == 0 || !windowFocused || !viewingLatest) return;
    long last = 0;
    for (Msg m : msgs) if (m.senderId != me.userId() && m.id < Long.MAX_VALUE / 2) last = Math.max(last, m.id);
    if (last == 0) return;
    if (c.unread != 0) {
      c.unread = 0;
      convList.refresh();
    }
    if (lastReadSent.getOrDefault(c.id, 0L) >= last) return;
    lastReadSent.put(c.id, last);
    app.fire(PacketType.MSG_READ_RECEIPT, Map.of("conversationId", c.id, "lastReadMessageId", last));
  }

  private void applyState(JsonNode n) {
    if (current == null || n.get("conversationId").asLong() != current.id) return;
    long upTo = n.get("upToMessageId").asLong();
    String state = n.get("state").asText();
    boolean changed = false;
    for (Msg m : msgs) {
      if (m.senderId == me.userId() && m.id <= upTo && rank(state) > rank(m.state)) { // chỉ tiến, không lùi
        m.state = state;
        changed = true;
      }
    }
    if (changed) renderMessages(false, false);
  }

  /** Gõ phím: gửi TYPING_START tối đa 1 lần / 3 giây; 3 giây ngừng gõ → TYPING_STOP. */
  private void onTyping(String text) {
    Conv c = current;
    if (c == null || c.id == 0 || text == null || text.isEmpty()) return;
    long now = System.currentTimeMillis();
    if (typingConvId != c.id || now - lastTypingSentMs >= 3_000) {
      lastTypingSentMs = now;
      typingConvId = c.id;
      app.fire(PacketType.TYPING_START, Map.of("conversationId", c.id));
    }
    typingStopTimer.playFromStart();
  }

  private void stopTyping() {
    typingStopTimer.stop();
    if (typingConvId != 0) {
      app.fire(PacketType.TYPING_STOP, Map.of("conversationId", typingConvId));
      typingConvId = 0;
      lastTypingSentMs = 0;
    }
  }

  private void onTypingIndicator(JsonNode n) {
    long convId = n.get("conversationId").asLong();
    long uid = n.get("userId").asLong();
    if (!n.path("isTyping").asBoolean()) {
      clearTyping(convId, uid);
      return;
    }
    typing.computeIfAbsent(convId, k -> new LinkedHashMap<>()).put(uid, n.path("displayName").asText("?"));
    typingTimers
        .computeIfAbsent(convId + ":" + uid, k -> {
          PauseTransition t = new PauseTransition(Duration.seconds(5)); // không nhận thêm START trong 5s → tự ẩn
          t.setOnFinished(e -> clearTyping(convId, uid));
          return t;
        })
        .playFromStart();
    refreshTypingLabel();
  }

  private void clearTyping(long convId, long uid) {
    Map<Long, String> m = typing.get(convId);
    if (m != null) m.remove(uid);
    PauseTransition t = typingTimers.remove(convId + ":" + uid);
    if (t != null) t.stop();
    refreshTypingLabel();
  }

  private void refreshTypingLabel() {
    Map<Long, String> m = current == null ? null : typing.get(current.id);
    typingLabel.setText(m == null || m.isEmpty() ? "" : String.join(", ", m.values()) + " đang soạn tin...");
  }

  // ------------------------------------------------------------- reconnect

  public void updateClockOffset(long serverTimeMs) {
    clockOffsetMs = serverTimeMs - System.currentTimeMillis();
  }

  public void setConnectionLost(boolean lost) {
    connBar.setVisible(lost);
  }

  /** Đăng nhập lại thành công: đồng bộ danh sách hội thoại và tin bị lỡ của hội thoại đang mở. */
  public void onReconnected(long serverTimeMs) {
    updateClockOffset(serverTimeMs);
    connBar.setVisible(false);
    toast("Đã kết nối lại");
    typing.clear();
    refreshTypingLabel();
    lastReadSent.clear();
    refreshConvs();
    if (current != null && current.id != 0) {
      viewingLatest = true;
      isLoadingHistory.set(false);
      loadPage(null, true);
    }
  }
}
