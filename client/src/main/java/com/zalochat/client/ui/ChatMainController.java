package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.EnumMap;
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
import javafx.event.Event;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.input.MouseEvent;
import javafx.geometry.Side;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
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
 * Giao diện chat 3 cột kiểu Zalo PC: thanh điều hướng dọc | danh sách (Tin nhắn / Danh bạ) | khung chat (F02, F03, F05, F06, F11, F12). Mọi I/O mạng chạy qua ClientApp.async (luồng nền),
 * mọi cập nhật UI chạy trên FX thread (kết quả async và onPush đều đã được ClientApp đưa về FX thread).
 */
public final class ChatMainController {

  private static final String[] REACTIONS = {"👍", "❤️", "😂", "😮", "😢", "😡"};
  private static final String THUMB_UP = new String(Character.toChars(0x1F44D));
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
  private enum Tab { MESSAGES, CONTACTS, LAN }

  private final ListView<JsonNode> userResults = new ListView<>();
  private final TextField userSearch = new TextField();
  private final Button avatarBtn = new Button();
  private final Map<Tab, Button> navBtns = new EnumMap<>(Tab.class);
  private final Label msgBadge = new Label();
  private final Label contactBadge = new Label();
  private final StackPane listArea = new StackPane();
  private final VBox contactsBox = new VBox(4);
  private final ScrollPane contactsScroll = new ScrollPane(contactsBox);
  private final List<JsonNode> friends = new ArrayList<>(); // FRIEND_LIST_RESULT.friends
  private final List<JsonNode> pendings = new ArrayList<>(); // FRIEND_LIST_RESULT.pending (INCOMING / OUTGOING)
  private Tab tab = Tab.MESSAGES;
  private boolean searching;
  private final Button voiceCallBtn = new Button();
  private final Button videoCallBtn = new Button();
  private final Button shareBtn = new Button();
  private final HBox shareBar = new HBox(10);
  private final HBox callBar = new HBox(10); // "Cuộc gọi nhóm đang diễn ra" [Tham gia]
  private final Label callLabel = new Label();
  private final Button callAction = new Button();
  private final Button watchOthersBtn = new Button("Xem màn hình");
  private final Label shareLabel = new Label();
  private final Button shareAction = new Button();
  private final StackPane headerAvatar = new StackPane();
  private final Button searchBtn = new Button();
  private final HBox searchRow = new HBox(8);
  private final Button likeBtn = new Button();
  private final Button previewBtn = new Button("Hiện xem trước");
  private final Button allTab = new Button("Tất cả");
  private final Button unreadTab = new Button("Chưa đọc");
  private final HBox filterRow = new HBox(18);
  private boolean unreadOnly;
  private final CallController calls;
  private final ScreenShareController shares;
  private final GroupCallController groupCalls;
  private final Label title = new Label("Chọn một hội thoại để bắt đầu");
  private final Label subtitle = new Label();
  private final Button manageBtn = new Button();
  private final TextField historySearch = new TextField();
  private final ListView<JsonNode> searchResults = new ListView<>();
  private final Button latestBtn = new Button("↓ Về tin mới nhất");
  private final VBox msgBox = new VBox(2);
  private final ScrollPane scroll = new ScrollPane(msgBox);
  private final TextField input = new TextField();
  private final Button sendBtn = new Button();
  private final Button emojiBtn = new Button();
  private final Label notice = ClientApp.message("notice");
  private final PauseTransition noticeTimer = new PauseTransition(Duration.seconds(4));
  private Popup emojiPopup;
  private final Label connBar = new Label("Mất kết nối - Đang kết nối lại...");
  private final Label typingLabel = new Label();
  private final Button fileBtn = new Button();
  private final Button imageBtn = new Button();
  private final Button videoBtn = new Button();
  private final Button soundBtn = new Button();
  private final Button micBtn = new Button();
  private final HBox recBar = new HBox(10);
  private final Label recTime = new Label("00:00");
  private final Canvas recWave = new Canvas(220, 34);
  private final ArrayDeque<Double> recLevels = new ArrayDeque<>();
  private final AudioRecorder recorder = new AudioRecorder();
  private final MediaBubbles media;
  private Node inputBar;
  private Parent rootView;
  private BorderPane rootPane;
  private Node navNode;
  private Node col2Node;
  private Node chatPaneNode;
  private Node mainRow;
  private volatile LanUdpPane lan;
  private Timeline recTimer;
  private long recStartNanos;
  private boolean recording;

  public ChatMainController(ClientApp app) {
    this.app = app;
    this.media = new MediaBubbles(app, this::window);
    this.calls = new CallController(app, this::window, this::toast, () -> me);
    this.shares = new ScreenShareController(app, this::window, this::toast, this::refreshShareBar, () -> me.userId());
    this.groupCalls = new GroupCallController(app, this::window, this::toast, this::refreshShareBar, () -> me.userId(), shares);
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
    navNode = buildNav();
    col2Node = buildListColumn();
    chatPaneNode = buildChatPane();
    HBox.setHgrow(chatPaneNode, Priority.ALWAYS);
    mainRow = new HBox(col2Node, chatPaneNode);
    root.setLeft(navNode);
    root.setCenter(mainRow);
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
    refreshFriends();
    selectTab(Tab.MESSAGES);
    return root;
  }

  // ---------------------------------------------------------------- 3 cột kiểu Zalo PC

  /** Cột 1: thanh điều hướng dọc ~64px nền xanh Zalo — avatar, tab Tin nhắn / Danh bạ / LAN (kèm huy hiệu), Đăng xuất. */
  private Node buildNav() {
    avatarBtn.setGraphic(Avatars.create(myName, me.userId(), 40));
    avatarBtn.getStyleClass().add("nav-avatar");
    avatarBtn.setTooltip(new Tooltip("Hồ sơ của tôi"));
    avatarBtn.setOnAction(e -> showProfileDialog());
    Region sp = new Region();
    VBox.setVgrow(sp, Priority.ALWAYS);
    Button logout = navButton(Icons.LOGOUT, "Đăng xuất");
    logout.setOnAction(e -> app.logout());
    VBox nav = new VBox(6, avatarBtn, navTab(Tab.MESSAGES, Icons.MESSAGE, "Tin nhắn", msgBadge), navTab(Tab.CONTACTS, Icons.CONTACTS, "Danh bạ", contactBadge), navTab(Tab.LAN, Icons.LAN, "Mạng LAN (UDP)", null), sp, logout);
    nav.setAlignment(Pos.TOP_CENTER);
    nav.getStyleClass().add("nav-bar");
    nav.setPrefWidth(64);
    nav.setMinWidth(64);
    nav.setMaxWidth(64);
    return nav;
  }

  /** Nút điều hướng chỉ có icon SVG trắng (tooltip tiếng Việt), nền bo tròn khi hover / đang chọn. */
  private Button navButton(String icon, String tip) {
    Button b = new Button();
    b.setGraphic(Icons.of(icon, 24, "#FFFFFF"));
    b.getStyleClass().add("nav-btn");
    b.setTooltip(new Tooltip(tip));
    b.setFocusTraversable(false);
    return b;
  }

  private Node navTab(Tab t, String icon, String tip, Label badge) {
    Button b = navButton(icon, tip);
    b.setOnAction(e -> selectTab(t));
    navBtns.put(t, b);
    StackPane box = new StackPane(b);
    if (badge != null) {
      badge.getStyleClass().add("unread-badge");
      badge.setVisible(false);
      badge.setMouseTransparent(true);
      StackPane.setAlignment(badge, Pos.TOP_RIGHT);
      StackPane.setMargin(badge, new Insets(0, 2, 0, 0));
      box.getChildren().add(badge);
    }
    return box;
  }

  private static void setBadge(Label l, long n) {
    l.setText(n > 99 ? "99+" : String.valueOf(n));
    l.setVisible(n > 0);
  }

  /** Huy hiệu đỏ: tổng tin chưa đọc (Tin nhắn) và số lời mời kết bạn đang chờ nhận (Danh bạ). */
  private void updateBadges() {
    setBadge(msgBadge, convs.values().stream().mapToLong(c -> c.unread).sum());
    setBadge(contactBadge, pendings.stream().filter(q -> "INCOMING".equals(q.path("direction").asText())).count());
  }

  private void selectTab(Tab t) {
    tab = t;
    if (t == Tab.LAN) {
      if (lan == null) lan = new LanUdpPane(me.username(), () -> selectTab(Tab.MESSAGES));
      rootPane.setCenter(lan.view());
    } else {
      rootPane.setCenter(mainRow);
      if (t == Tab.CONTACTS) refreshFriends();
    }
    showList();
    navBtns.forEach((k, b) -> {
      b.getStyleClass().remove("nav-active");
      if (k == t) b.getStyleClass().add("nav-active");
    });
  }

  /** Cột 2 hiển thị một trong ba danh sách: kết quả tìm kiếm (đè lên tất cả), Danh bạ, hoặc Hội thoại (kèm hàng lọc Tất cả / Chưa đọc). */
  private void showList() {
    userResults.setVisible(searching);
    contactsScroll.setVisible(!searching && tab == Tab.CONTACTS);
    convList.setVisible(!searching && tab != Tab.CONTACTS);
    boolean filters = !searching && tab == Tab.MESSAGES;
    filterRow.setVisible(filters);
    filterRow.setManaged(filters);
  }

  /** Nút icon vuông bo góc dùng trong thanh công cụ (hover nền xám nhạt). */
  private static Button toolBtn(Button b, String icon, double size, String tip) {
    b.setGraphic(Icons.of(icon, size));
    b.getStyleClass().add("tool-btn");
    b.setTooltip(new Tooltip(tip));
    b.setFocusTraversable(false);
    b.managedProperty().bind(b.visibleProperty());
    return b;
  }

  /** Nút gọi thoại / Video Call có viền bo góc chuẩn Zalo PC trên header. */
  private static Button callHeaderBtn(Button b, String icon, String tip) {
    b.setGraphic(Icons.of(icon, 18));
    b.getStyleClass().add("call-header-btn");
    b.setTooltip(new Tooltip(tip));
    b.setFocusTraversable(false);
    b.managedProperty().bind(b.visibleProperty());
    return b;
  }

  /** Cột 2 (310px): ô tìm kiếm bo tròn + Kết bạn + Tạo nhóm, hàng lọc Tất cả | Chưa đọc, rồi danh sách động theo tab. */
  private Node buildListColumn() {
    userSearch.setPromptText("Tìm kiếm (Gmail hoặc tên)");
    userSearch.getStyleClass().add("search-field");
    PauseTransition debounce = new PauseTransition(Duration.millis(300));
    userSearch.textProperty().addListener((o, a, b) -> debounce.playFromStart());
    debounce.setOnFinished(e -> searchUsers());
    userSearch.setOnAction(e -> {
      debounce.stop();
      searchUsers();
    });
    HBox.setHgrow(userSearch, Priority.ALWAYS);
    HBox pill = new HBox(6, Icons.of(Icons.SEARCH, 16, "#7589A3"), userSearch);
    pill.setAlignment(Pos.CENTER_LEFT);
    pill.getStyleClass().add("search-pill");
    HBox.setHgrow(pill, Priority.ALWAYS);
    Button addFriend = toolBtn(new Button(), Icons.ADD_FRIEND, 20, "Kết bạn qua Gmail");
    addFriend.setOnAction(e -> showAddFriendDialog());
    Button newGroup = toolBtn(new Button(), Icons.ADD_GROUP, 20, "Tạo nhóm");
    newGroup.setOnAction(e -> GroupModal.showCreate(app, newGroup.getScene().getWindow(), this::refreshConvs));
    HBox bar = new HBox(6, pill, addFriend, newGroup);
    bar.setAlignment(Pos.CENTER_LEFT);

    for (Button t : new Button[] {allTab, unreadTab}) t.getStyleClass().add("filter-tab");
    allTab.getStyleClass().add("filter-active");
    allTab.setOnAction(e -> setUnreadOnly(false));
    unreadTab.setOnAction(e -> setUnreadOnly(true));
    filterRow.getChildren().addAll(allTab, unreadTab);
    filterRow.setAlignment(Pos.CENTER_LEFT);
    filterRow.setPadding(new Insets(0, 4, 0, 4));

    convList.setCellFactory(lv -> new ConvCell());
    convList.getStyleClass().add("conv-list");
    convList.setFixedCellSize(68);
    userResults.setCellFactory(lv -> new UserHitCell());
    userResults.getStyleClass().add("conv-list");
    userResults.setVisible(false);
    contactsScroll.setFitToWidth(true);
    contactsScroll.getStyleClass().add("contacts-scroll");
    contactsBox.setPadding(new Insets(2));
    contactsScroll.setVisible(false);
    listArea.getChildren().addAll(convList, contactsScroll, userResults);

    VBox col = new VBox(8, bar, filterRow, listArea);
    VBox.setVgrow(listArea, Priority.ALWAYS);
    col.getStyleClass().add("side-panel");
    col.setPrefWidth(310);
    col.setMinWidth(310);
    col.setMaxWidth(310);
    return col;
  }

  private void setUnreadOnly(boolean on) {
    unreadOnly = on;
    allTab.getStyleClass().remove("filter-active");
    unreadTab.getStyleClass().remove("filter-active");
    (on ? unreadTab : allTab).getStyleClass().add("filter-active");
    resortConvs();
  }

  /** Nút "Kết bạn qua Gmail": hỏi Gmail rồi đưa vào ô tìm kiếm để hiện kết quả kèm nút Kết bạn. */
  private void showAddFriendDialog() {
    javafx.scene.control.TextInputDialog d = new javafx.scene.control.TextInputDialog();
    d.initOwner(window());
    d.setTitle("Kết bạn");
    d.setHeaderText("Nhập địa chỉ Gmail của người bạn muốn kết bạn");
    d.setContentText("Gmail:");
    d.showAndWait().map(String::trim).filter(s -> !s.isEmpty()).ifPresent(s -> {
      selectTab(Tab.MESSAGES);
      userSearch.setText(s);
    });
  }

  /** Nút nhỏ trong hàng danh sách; nuốt sự kiện click để không kích hoạt "mở chat" của cả hàng. */
  private static Button actionBtn(String text, String style, Runnable action) {
    Button b = new Button(text);
    b.getStyleClass().addAll("mini", style);
    b.setOnAction(e -> action.run());
    b.addEventHandler(MouseEvent.MOUSE_CLICKED, Event::consume);
    return b;
  }

  /** Một kết quả tìm kiếm: bấm hàng = nhắn tin; nút bên phải theo quan hệ (Kết bạn / Hủy lời mời / Đồng ý + Từ chối / Bạn bè). */
  private final class UserHitCell extends ListCell<JsonNode> {
    @Override
    protected void updateItem(JsonNode u, boolean empty) {
      super.updateItem(u, empty);
      if (empty || u == null) {
        setGraphic(null);
        setOnMouseClicked(null);
        return;
      }
      long uid = u.get("userId").asLong();
      String dn = u.get("displayName").asText();
      Label name = new Label(dn);
      name.getStyleClass().add("conv-name");
      Label sub = new Label("@" + u.get("username").asText());
      sub.getStyleClass().add("conv-last");
      Region sp = new Region();
      HBox.setHgrow(sp, Priority.ALWAYS);
      HBox row = new HBox(8, Avatars.withPresence(dn, uid, 40, "ONLINE".equals(u.path("status").asText())), new VBox(2, name, sub), sp);
      row.setAlignment(Pos.CENTER_LEFT);
      switch (u.path("relation").asText("NONE")) {
        case "PENDING_SENT" -> row.getChildren().add(actionBtn("Hủy lời mời", "danger", () -> friendCall(PacketType.FRIEND_REQUEST_RESPOND, uid, "REJECT")));
        case "PENDING_RECEIVED" -> row.getChildren().addAll(
            actionBtn("Đồng ý", "mini-primary", () -> friendCall(PacketType.FRIEND_REQUEST_RESPOND, uid, "ACCEPT")),
            actionBtn("Từ chối", "danger", () -> friendCall(PacketType.FRIEND_REQUEST_RESPOND, uid, "REJECT")));
        case "ACCEPTED" -> {
          Label l = new Label("Bạn bè");
          l.getStyleClass().add("conv-time");
          row.getChildren().add(l);
        }
        default -> row.getChildren().add(actionBtn("Kết bạn", "mini-primary", () -> friendCall(PacketType.FRIEND_REQUEST_SEND, uid, null)));
      }
      setGraphic(row);
      setOnMouseClicked(ev -> startChatWith(u));
    }
  }

  // ---------------------------------------------------------------- bạn bè (Danh bạ)

  private void friendCall(PacketType type, long target, String action) {
    Map<String, Object> body = new HashMap<>();
    body.put("targetUserId", target);
    if (action != null) body.put("action", action);
    call(type, body, reply -> applyFriendStatus(reply.payload(), false), null);
  }

  /** FRIEND_LIST_FETCH: nạp bạn bè + lời mời đang chờ, cập nhật Online/Offline, huy hiệu và tab Danh bạ. */
  private void refreshFriends() {
    call(
        PacketType.FRIEND_LIST_FETCH,
        Map.of(),
        reply -> {
          friends.clear();
          pendings.clear();
          reply.payload().path("friends").forEach(f -> {
            friends.add(f);
            long uid = f.get("userId").asLong();
            names.put(uid, f.get("displayName").asText());
            online.put(uid, "ONLINE".equals(f.path("status").asText()));
            if (f.hasNonNull("lastSeenAt")) lastSeen.put(uid, f.get("lastSeenAt").asLong());
          });
          reply.payload().path("pending").forEach(pendings::add);
          renderContacts();
          updateBadges();
          convList.refresh();
        },
        null);
  }

  /** FRIEND_STATUS_UPDATED (phản hồi của mình hoặc push từ phía kia): đồng bộ nút trong kết quả tìm kiếm rồi nạp lại danh bạ. */
  private void applyFriendStatus(JsonNode n, boolean pushed) {
    long uid = n.get("userId").asLong();
    String rel = n.path("relation").asText("NONE");
    for (JsonNode it : userResults.getItems()) {
      if (it.get("userId").asLong() == uid && it instanceof ObjectNode o) o.put("relation", rel);
    }
    userResults.refresh();
    if (pushed && "ACCEPTED".equals(rel)) toast(n.path("displayName").asText("?") + " đã trở thành bạn của bạn");
    refreshFriends();
  }

  private void renderContacts() {
    contactsBox.getChildren().clear();
    contactsBox.getChildren().add(sectionTitle("Lời mời kết bạn (" + pendings.size() + ")"));
    if (pendings.isEmpty()) contactsBox.getChildren().add(emptyNote("Không có lời mời nào"));
    for (JsonNode q : pendings) {
      long uid = q.get("userId").asLong();
      String dn = q.get("displayName").asText();
      boolean incoming = "INCOMING".equals(q.path("direction").asText());
      Label name = new Label(dn);
      name.getStyleClass().add("conv-name");
      Label sub = new Label(incoming ? "Muốn kết bạn với bạn" : "Bạn đã gửi lời mời");
      sub.getStyleClass().add("conv-last");
      HBox row = contactRow(Avatars.create(dn, uid, 38), new VBox(2, name, sub));
      if (incoming) {
        row.getChildren().addAll(
            actionBtn("Đồng ý", "mini-primary", () -> friendCall(PacketType.FRIEND_REQUEST_RESPOND, uid, "ACCEPT")),
            actionBtn("Từ chối", "danger", () -> friendCall(PacketType.FRIEND_REQUEST_RESPOND, uid, "REJECT")));
      } else {
        row.getChildren().add(actionBtn("Hủy", "danger", () -> friendCall(PacketType.FRIEND_REQUEST_RESPOND, uid, "REJECT")));
      }
      contactsBox.getChildren().add(row);
    }
    contactsBox.getChildren().add(sectionTitle("Bạn bè (" + friends.size() + ")"));
    if (friends.isEmpty()) contactsBox.getChildren().add(emptyNote("Chưa có bạn bè. Nhập Gmail ở ô tìm kiếm để kết bạn."));
    for (JsonNode f : friends) {
      long uid = f.get("userId").asLong();
      String dn = f.get("displayName").asText();
      Label name = new Label(dn);
      name.getStyleClass().add("conv-name");
      Label sub = new Label(presenceText(uid));
      sub.getStyleClass().add("conv-presence");
      HBox row = contactRow(Avatars.withPresence(dn, uid, 40, online.getOrDefault(uid, false)), new VBox(2, name, sub));
      row.getChildren().add(actionBtn("Hủy kết bạn", "danger", () -> confirmRemoveFriend(uid, dn)));
      row.setOnMouseClicked(ev -> startChatWith(f));
      contactsBox.getChildren().add(row);
    }
  }

  private HBox contactRow(Node avatar, VBox text) {
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);
    HBox row = new HBox(8, avatar, text, sp);
    row.setAlignment(Pos.CENTER_LEFT);
    row.getStyleClass().add("contact-row");
    return row;
  }

  private static Label sectionTitle(String text) {
    Label l = new Label(text);
    l.getStyleClass().add("section-title");
    return l;
  }

  private static Label emptyNote(String text) {
    Label l = new Label(text);
    l.getStyleClass().add("conv-last");
    l.setWrapText(true);
    l.setPadding(new Insets(2, 6, 6, 6));
    return l;
  }

  private void confirmRemoveFriend(long uid, String displayName) {
    Alert a = new Alert(Alert.AlertType.CONFIRMATION, "Hủy kết bạn với " + displayName + "?", ButtonType.OK, ButtonType.CANCEL);
    a.initOwner(window());
    a.setHeaderText(null);
    a.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> friendCall(PacketType.FRIEND_REMOVE, uid, null));
  }

  private Node buildChatPane() {
    title.getStyleClass().add("chat-title");
    subtitle.getStyleClass().add("chat-subtitle");
    VBox titles = new VBox(2, title, subtitle);
    titles.setAlignment(Pos.CENTER_LEFT);
    headerAvatar.setMinSize(44, 44);
    headerAvatar.setPrefSize(44, 44);
    headerAvatar.setMaxSize(44, 44);
    Region sp = new Region();
    HBox.setHgrow(sp, Priority.ALWAYS);

    callHeaderBtn(voiceCallBtn, Icons.CALL, "Gọi thoại");
    callHeaderBtn(videoCallBtn, Icons.VIDEO, "Video Call");
    toolBtn(shareBtn, Icons.SCREEN, 20, "Chia sẻ màn hình");
    toolBtn(searchBtn, Icons.SEARCH, 20, "Tìm tin nhắn");
    toolBtn(manageBtn, Icons.INFO, 20, "Thông tin / Thành viên nhóm");
    shareBtn.getStyleClass().add("round-btn");
    searchBtn.getStyleClass().add("round-btn");
    manageBtn.getStyleClass().add("round-btn");
    manageBtn.setOnAction(e -> manageGroup());
    voiceCallBtn.setOnAction(e -> {
      if (current == null) return;
      if (current.isGroup()) groupCalls.join(current.id, convTitle(current), calls.inCall()); // phòng họp nhóm
      else if (groupCalls.inRoom()) toast("Bạn đang ở cuộc gọi nhóm");
      else calls.startCall(peerId(current), convTitle(current), current.id == 0 ? null : current.id, false);
    });
    videoCallBtn.setOnAction(e -> {
      if (current == null) return;
      if (current.isGroup()) toast("Hội thoại nhóm dùng phòng họp ở nút Gọi thoại");
      else if (groupCalls.inRoom()) toast("Bạn đang ở cuộc gọi nhóm");
      else calls.startCall(peerId(current), convTitle(current), current.id == 0 ? null : current.id, true);
    });
    shareBtn.setOnAction(e -> {
      if (current == null) return;
      if (current.id == 0) toast("Hãy gửi một tin nhắn trước khi chia sẻ màn hình");
      else shares.toggle(current.id);
    });
    HBox callBtns = new HBox(8, voiceCallBtn, videoCallBtn);
    callBtns.setAlignment(Pos.CENTER_LEFT);
    HBox header = new HBox(12, headerAvatar, titles, sp, callBtns, shareBtn, searchBtn, manageBtn);
    header.setAlignment(Pos.CENTER_LEFT);
    header.getStyleClass().add("chat-header");
    header.setMinHeight(68);
    header.setPrefHeight(68);
    header.setMaxHeight(68);

    // thanh tìm tin nhắn: chỉ xổ ra khi bấm biểu tượng kính lúp
    historySearch.setPromptText("Tìm tin nhắn trong hội thoại...");
    historySearch.getStyleClass().add("search-field");
    historySearch.setOnAction(e -> searchHistory());
    HBox.setHgrow(historySearch, Priority.ALWAYS);
    Button closeSearch = toolBtn(new Button(), Icons.CLOSE, 16, "Đóng tìm kiếm");
    closeSearch.setOnAction(e -> toggleSearchRow(false));
    HBox pill = new HBox(6, Icons.of(Icons.SEARCH, 16, "#7589A3"), historySearch);
    pill.setAlignment(Pos.CENTER_LEFT);
    pill.getStyleClass().add("search-pill");
    HBox.setHgrow(pill, Priority.ALWAYS);
    searchRow.getChildren().setAll(pill, closeSearch);
    searchRow.setAlignment(Pos.CENTER_LEFT);
    searchRow.getStyleClass().add("search-row");
    searchRow.setVisible(false);
    searchRow.managedProperty().bind(searchRow.visibleProperty());
    searchBtn.setOnAction(e -> toggleSearchRow(!searchRow.isVisible()));

    // banner duy nhất cho chia sẻ màn hình
    shareLabel.getStyleClass().add("share-label");
    shareAction.getStyleClass().add("mini");
    previewBtn.getStyleClass().addAll("mini", "mini-ghost");
    previewBtn.setOnAction(e -> shares.showPreview());
    previewBtn.managedProperty().bind(previewBtn.visibleProperty());
    previewBtn.setVisible(false);
    Region shareSp = new Region();
    HBox.setHgrow(shareSp, Priority.ALWAYS);
    shareBar.getChildren().setAll(Icons.of(Icons.SCREEN, 16, "#0B4FB3"), shareLabel, shareSp, previewBtn, shareAction);
    shareBar.setAlignment(Pos.CENTER_LEFT);
    shareBar.getStyleClass().add("share-bar");
    shareBar.setVisible(false);
    shareBar.managedProperty().bind(shareBar.visibleProperty());
    watchOthersBtn.getStyleClass().addAll("mini", "mini-primary");
    watchOthersBtn.managedProperty().bind(watchOthersBtn.visibleProperty());
    watchOthersBtn.setVisible(false);
    shareBar.getChildren().add(shareBar.getChildren().size() - 2, watchOthersBtn);

    callLabel.getStyleClass().add("share-label");
    callAction.getStyleClass().addAll("mini", "mini-primary");
    Region callSp = new Region();
    HBox.setHgrow(callSp, Priority.ALWAYS);
    callBar.getChildren().setAll(Icons.of(Icons.CALL, 16, "#0B4FB3"), callLabel, callSp, callAction);
    callBar.setAlignment(Pos.CENTER_LEFT);
    callBar.getStyleClass().add("share-bar");
    callBar.setVisible(false);
    callBar.managedProperty().bind(callBar.visibleProperty());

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

    msgBox.setPadding(new Insets(12, 16, 12, 16));
    scroll.setFitToWidth(true);
    scroll.getStyleClass().add("msg-area");
    scroll.vvalueProperty().addListener((o, a, v) -> {
      if (v.doubleValue() <= 0.01 && System.nanoTime() > ignoreScrollUntilNanos) loadOlder(); // cuộn lên đầu → tải thêm tin cũ (Cursor Pagination)
    });

    // khung nhập 2 tầng: thanh công cụ (40px) + vùng soạn thảo (54px)
    toolBtn(imageBtn, Icons.IMAGE, 20, "Gửi ảnh (hoặc dán Ctrl+V)");
    toolBtn(fileBtn, Icons.ATTACH, 20, "Đính kèm file (tối đa 50 MB)");
    toolBtn(videoBtn, Icons.VIDEO, 20, "Gửi video .mp4 (tối đa 100 MB)");
    toolBtn(soundBtn, Icons.AUDIO, 20, "Gửi âm thanh .wav / .mp3");
    toolBtn(micBtn, Icons.MIC, 20, "Ghi âm micro");
    toolBtn(emojiBtn, Icons.EMOJI, 22, "Biểu tượng cảm xúc");
    toolBtn(likeBtn, Icons.LIKE, 24, "Gửi nhanh 👍");
    toolBtn(sendBtn, Icons.SEND, 22, "Gửi (Enter)");
    likeBtn.setGraphic(Icons.of(Icons.LIKE, 24, "#0068FF"));
    sendBtn.setGraphic(Icons.of(Icons.SEND, 22, "#0068FF"));
    emojiBtn.getStyleClass().add("composer-btn");
    likeBtn.getStyleClass().add("composer-btn");
    sendBtn.getStyleClass().add("composer-btn");
    fileBtn.setOnAction(e -> pick(
        "Chọn tệp",
        "FILE",
        new FileChooser.ExtensionFilter("Tất cả tệp (*.*)", "*.*"),
        new FileChooser.ExtensionFilter("Tài liệu PDF (*.pdf)", "*.pdf"),
        new FileChooser.ExtensionFilter("Tài liệu Office (*.doc, *.docx, *.xls, *.xlsx, *.ppt, *.pptx)", "*.doc", "*.docx", "*.xls", "*.xlsx", "*.ppt", "*.pptx")));
    imageBtn.setOnAction(e -> pick("Chọn ảnh", "IMAGE", new FileChooser.ExtensionFilter("Ảnh", "*.png", "*.jpg", "*.jpeg", "*.gif", "*.webp")));
    videoBtn.setOnAction(e -> pick("Chọn video", "VIDEO", new FileChooser.ExtensionFilter("Video MP4", "*.mp4")));
    soundBtn.setOnAction(e -> pick("Chọn âm thanh", "SOUND", new FileChooser.ExtensionFilter("Âm thanh", "*.wav", "*.mp3")));
    micBtn.setOnAction(e -> startRecording());
    emojiBtn.setOnAction(e -> toggleEmojiPicker());
    sendBtn.setOnAction(e -> sendMessage());
    likeBtn.setOnAction(e -> quickLike());
    input.setPromptText("Nhập tin nhắn...");
    input.getStyleClass().add("composer-input");
    HBox.setHgrow(input, Priority.ALWAYS);
    input.setOnAction(e -> sendMessage());
    input.addEventFilter(KeyEvent.KEY_PRESSED, this::onPasteKey);
    sendBtn.visibleProperty().bind(input.textProperty().isNotEmpty()); // có chữ → máy bay giấy; rỗng → 👍 gửi nhanh
    likeBtn.visibleProperty().bind(sendBtn.visibleProperty().not());
    HBox tools = new HBox(2, imageBtn, fileBtn, videoBtn, soundBtn, micBtn);
    tools.setAlignment(Pos.CENTER_LEFT);
    tools.getStyleClass().add("composer-tools");
    tools.setMinHeight(40);
    tools.setPrefHeight(40);
    HBox typeRow = new HBox(6, input, emojiBtn, likeBtn, sendBtn);
    typeRow.setAlignment(Pos.CENTER);
    typeRow.getStyleClass().add("composer-row");
    typeRow.setMinHeight(54);
    typeRow.setPrefHeight(54);
    VBox composer = new VBox(tools, typeRow);
    composer.getStyleClass().add("composer");
    composer.managedProperty().bind(composer.visibleProperty());
    inputBar = composer;
    buildRecBar();

    typingLabel.getStyleClass().add("typing-label");
    typingLabel.managedProperty().bind(typingLabel.visibleProperty());
    typingLabel.visibleProperty().bind(typingLabel.textProperty().isNotEmpty());
    input.textProperty().addListener((o, a, t) -> onTyping(t));

    VBox top = new VBox(header, searchRow, callBar, shareBar, notice, searchResults, latestBtn);
    BorderPane pane = new BorderPane();
    pane.setTop(top);
    pane.setCenter(scroll);
    pane.setBottom(new VBox(typingLabel, composer, recBar));
    pane.getStyleClass().add("chat-pane");
    return pane;
  }

  private void toggleSearchRow(boolean show) {
    searchRow.setVisible(show);
    if (show) historySearch.requestFocus();
    else {
      historySearch.clear();
      searchResults.setVisible(false);
    }
  }

  /** Nút 👍 (hiện khi ô nhập rỗng): gửi ngay tin "👍". */
  private void quickLike() {
    if (current == null) return;
    input.setText(THUMB_UP);
    sendMessage();
  }

  /** Gọi khi rời màn hình chat (đăng xuất, bị đá, thoát app): đóng mọi socket UDP LAN, dừng ghi âm. Idempotent. */
  public void dispose() {
    media.stopVideo(); // đăng xuất / đóng app: giải phóng trình phát video
    calls.shutdown();
    groupCalls.shutdown();
    shares.shutdown();
    if (lan != null) lan.close();
    if (recording) {
      recording = false;
      recorder.cancel();
    }
  }

  private void setChatEnabled(boolean on) {
    input.setDisable(!on);
    sendBtn.setDisable(!on);
    likeBtn.setDisable(!on);
    emojiBtn.setDisable(!on);
    for (Button b : new Button[] {fileBtn, imageBtn, videoBtn, soundBtn, micBtn}) b.setDisable(!on);
    historySearch.setDisable(!on);
    searchBtn.setDisable(!on);
    voiceCallBtn.setDisable(!on);
    videoCallBtn.setDisable(!on);
    shareBtn.setDisable(!on);
    manageBtn.setVisible(on && current != null && current.isGroup());
    voiceCallBtn.setVisible(on && current != null && (!current.isGroup() || current.id != 0)); // nhóm: phòng họp nhiều người
    voiceCallBtn.setTooltip(new Tooltip(current != null && current.isGroup() ? "Cuộc gọi nhóm (phòng họp)" : "Gọi thoại"));
    videoCallBtn.setVisible(on && current != null && !current.isGroup());
    shareBtn.setVisible(on);
    searchBtn.setVisible(on);
    if (!on) {
      headerAvatar.getChildren().clear();
      input.setPromptText("Nhập tin nhắn...");
      toggleSearchRow(false);
    }
    refreshShareBar();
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

  /**
   * Banner của hội thoại đang mở: thanh cuộc gọi nhóm ("N người đang trong cuộc gọi" [Tham gia]/[Mở phòng họp]) và thanh chia sẻ màn hình
   * ("A, B đang chia sẻ màn hình" [Xem] hoặc "Bạn đang chia sẻ..." [Xem màn hình] [Hiện xem trước] [Dừng chia sẻ]).
   */
  private void refreshShareBar() {
    if (groupCalls != null) groupCalls.onShareChanged();
    refreshCallBar();
    long conv = current == null ? 0 : current.id;
    List<ScreenShareController.Sharer> all = conv == 0 ? List.of() : shares.sharersOf(conv);
    shareBar.setVisible(!all.isEmpty());
    if (all.isEmpty()) {
      previewBtn.setVisible(false);
      watchOthersBtn.setVisible(false);
      shareBtn.setTooltip(new Tooltip("Chia sẻ màn hình"));
      return;
    }
    boolean mine = shares.isSharing(conv);
    List<String> others = shares.othersOf(conv).stream().map(x -> names.getOrDefault(x.userId(), x.name())).toList();
    String who = String.join(", ", others);
    shareLabel.setText(mine ? (others.isEmpty() ? "Bạn đang chia sẻ màn hình" : "Bạn và " + who + " đang chia sẻ màn hình") : who + " đang chia sẻ màn hình");
    shareAction.setText(mine ? "Dừng chia sẻ" : "Xem");
    shareAction.getStyleClass().removeAll("mini-primary", "danger");
    shareAction.getStyleClass().add(mine ? "danger" : "mini-primary");
    previewBtn.setVisible(mine);
    watchOthersBtn.setVisible(mine && !others.isEmpty());
    watchOthersBtn.setOnAction(e -> shares.watch(conv));
    shareAction.setOnAction(e -> {
      if (mine) shares.toggle(conv);
      else shares.watch(conv);
    });
    shareBtn.setTooltip(new Tooltip(mine ? "Dừng chia sẻ màn hình" : "Chia sẻ màn hình"));
  }

  private void refreshCallBar() {
    long conv = current == null ? 0 : current.id;
    List<GroupCallController.Participant> ps = conv == 0 || groupCalls == null ? List.of() : groupCalls.participants(conv);
    callBar.setVisible(!ps.isEmpty());
    if (ps.isEmpty()) return;
    boolean joined = groupCalls.inRoom(conv);
    callLabel.setText(joined ? "Bạn đang trong cuộc gọi nhóm (" + ps.size() + " người)" : ps.size() + " người đang trong cuộc gọi nhóm");
    callAction.setText(joined ? "Mở phòng họp" : "Tham gia");
    callAction.setOnAction(e -> {
      if (joined) groupCalls.showDialog();
      else groupCalls.join(conv, convTitle(current), calls.inCall());
    });
  }

  private void toast(String text) {
    notice.setText(text);
    noticeTimer.playFromStart();
  }

  // ----------------------------------------------------- conversation list

  private void refreshConvs() {
    call(PacketType.CONV_LIST_FETCH, Map.of(), reply -> applyConvList(reply.payload()), null);
  }

  /** Nạp CONV_LIST_RESULT.payload vào danh sách hội thoại (cũng được test giao diện dùng để nạp dữ liệu mẫu). */
  void applyConvList(JsonNode payload) {
  long currentId = current == null ? 0 : current.id;
  convs.clear();
  for (JsonNode n : payload.path("conversations")) {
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
  }

  private void resortConvs() {
    List<Conv> sorted = new ArrayList<>(convs.values());
    sorted.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
    if (unreadOnly) sorted.removeIf(x -> x.unread <= 0);
    convItems.setAll(sorted);
    updateBadges();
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
      getStyleClass().remove("conv-selected"); // ô tái chế khi rỗng không được giữ nền "đang chọn" (nguồn gốc các thanh xanh nhạt thừa ở đáy cột)
      if (empty || c == null) {
        setGraphic(null);
        setOnMouseClicked(null);
        return;
      }
      Label name = new Label(convTitle(c));
      name.getStyleClass().add("conv-name");
      String preview = c.last == null ? "" : (c.last.senderId == me.userId() ? "Bạn: " : (c.isGroup() ? names.getOrDefault(c.last.senderId, c.last.senderName) + ": " : "")) + previewOf(c.last);
      Label last = new Label(preview);
      last.getStyleClass().add("conv-last");
      last.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
      Label time = new Label(c.last == null ? "" : TimeUtil.relative(c.last.timeMs, serverNow(), zone));
      time.getStyleClass().add("conv-time");
      VBox mid = new VBox(4, name, last);
      mid.setAlignment(Pos.CENTER_LEFT);
      mid.setMinWidth(0);
      HBox.setHgrow(mid, Priority.ALWAYS);
      VBox right = new VBox(6, time);
      right.setAlignment(Pos.CENTER_RIGHT);
      right.setMinWidth(Region.USE_PREF_SIZE); // giờ + badge không bị cắt, phần tin cuối mới là phần co lại
      if (c.unread > 0) {
        Label badge = new Label(c.unread > 99 ? "99+" : String.valueOf(c.unread));
        badge.getStyleClass().add("unread-badge");
        badge.setMinWidth(Region.USE_PREF_SIZE);
        right.getChildren().add(badge);
      }
      Node avatar =
          c.isGroup()
              ? Avatars.create(convTitle(c), convColorKey(c), 44)
              : Avatars.withPresence(convTitle(c), convColorKey(c), 44, online.getOrDefault(peerId(c), false));
      HBox row = new HBox(12, avatar, mid, right);
      row.setAlignment(Pos.CENTER_LEFT);
      row.maxWidthProperty().bind(widthProperty().subtract(22)); // không rộng hơn ô → không sinh thanh cuộn ngang
      row.prefWidthProperty().bind(widthProperty().subtract(22));
      setGraphic(row);
      if (current != null && current.id == c.id && c.id != 0) getStyleClass().add("conv-selected");
      setOnMouseClicked(ev -> openConv(c));
    }
  }

  // ------------------------------------------------------------ user search

  /** USER_SEARCH_REQUEST: Gmail (khớp chính xác), username hoặc tên hiển thị; kết quả kèm quan hệ bạn bè. */
  private void searchUsers() {
    String kw = userSearch.getText().trim();
    if (kw.isEmpty()) {
      searching = false;
      showList();
      return;
    }
    call(
        PacketType.USER_SEARCH_REQUEST,
        Map.of("keyword", kw),
        reply -> {
          if (userSearch.getText().trim().isEmpty()) return;
          List<JsonNode> users = new ArrayList<>();
          reply.payload().path("users").forEach(users::add);
          userResults.getItems().setAll(users);
          searching = true;
          showList();
          if (users.isEmpty()) toast("Không tìm thấy người dùng nào");
        },
        null);
  }

  private void startChatWith(JsonNode u) {
    long uid = u.get("userId").asLong();
    names.put(uid, u.get("displayName").asText());
    userSearch.clear();
    searching = false;
    selectTab(Tab.MESSAGES);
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
    media.stopVideo(); // đổi hội thoại: dừng video đang phát trong bong bóng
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
    toggleSearchRow(false);
    updateHeader();
    setChatEnabled(true);
    renderMessages(true, false);
    convList.refresh();
    updateBadges();
    refreshTypingLabel();
    if (c.id != 0) loadPage(null, true);
    input.requestFocus();
  }

  private void closeChat(String why) {
    media.stopVideo();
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
    String t = convTitle(current);
    title.setText(t);
    long peer = current.isGroup() ? 0 : peerId(current);
    boolean on = !current.isGroup() && online.getOrDefault(peer, false);
    headerAvatar.getChildren().setAll(current.isGroup() ? Avatars.create(t, convColorKey(current), 44) : Avatars.withPresence(t, convColorKey(current), 44, on));
    subtitle.setText(current.isGroup() ? current.members.size() + " thành viên" : presenceText(peer));
    subtitle.getStyleClass().remove("subtitle-online");
    if (on) subtitle.getStyleClass().add("subtitle-online");
    input.setPromptText("Nhập tin nhắn tới " + t + "...");
    manageBtn.setVisible(current.isGroup());
    voiceCallBtn.setVisible(!current.isGroup() || current.id != 0);
    videoCallBtn.setVisible(!current.isGroup());
    refreshShareBar();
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
          applyHistoryPage(reply.payload(), before, replace);
        },
        () -> isLoadingHistory.set(false));
  }

  /** Áp một trang HISTORY_RESULT vào danh sách tin của hội thoại đang mở. */
  void applyHistoryPage(JsonNode p, Long before, boolean replace) {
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
  }

  /** Dùng cho test giao diện: mở hội thoại đã nạp bằng {@link #applyConvList} và hiển thị lịch sử mẫu, không cần Server. */
  void openForPreview(long conversationId, JsonNode history) {
    openConv(convs.get(conversationId));
    applyHistoryPage(history, null, true);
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

  private void pick(String title, String type, FileChooser.ExtensionFilter... filters) {
    FileChooser fc = new FileChooser();
    fc.setTitle(title);
    if (filters != null) {
      for (FileChooser.ExtensionFilter f : filters) if (f != null) fc.getExtensionFilters().add(f);
    }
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
    if (m.item == null) return THUMB_UP.equals(m.content.strip()) ? "[Thích]" : m.content;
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
        // [ÔN TẬP] Nhận được tin -> báo ngay "đã nhận" cho người gửi
        app.fire(PacketType.MSG_DELIVERED_ACK, Map.of("conversationId", m.convId, "messageId", m.id)); // đã nhận → báo người gửi
        onIncoming(m);
      }
      case MSG_STATE_UPDATED -> applyState(n);
      case PRESENCE_UPDATE -> {
        long uid = n.get("userId").asLong();
        // [ÔN TẬP] PRESENCE_UPDATE: cập nhật chấm xanh Online/Offline
        online.put(uid, "ONLINE".equals(n.get("status").asText()));
        lastSeen.put(uid, n.path("lastSeenAt").asLong());
        convList.refresh();
        updateHeader();
        if (tab == Tab.CONTACTS) renderContacts();
      }
      case TYPING_INDICATOR -> onTypingIndicator(n);
      case MSG_REACTION_UPDATED -> applyReaction(n);
      case GROUP_CREATED -> refreshConvs();
      case FRIEND_REQUEST_INCOMING -> {
        toast(n.path("displayName").asText("?") + " đã gửi lời mời kết bạn");
        refreshFriends();
      }
      case FRIEND_STATUS_UPDATED -> applyFriendStatus(n, true);
      case GROUP_MEMBER_UPDATED -> {
        if (n.path("targetUserId").asLong() == me.userId() && n.path("action").asText().equals("REMOVE")) toast("Bạn đã bị xóa khỏi một nhóm");
        refreshConvs();
      }
      case USER_PROFILE_UPDATED -> applyProfile(n);
      case CALL_INCOMING, CALL_ACCEPT, CALL_REJECT, CALL_END, CALL_BUSY -> calls.onPush(p);
      case SCREEN_SHARE_STATE -> shares.onState(n);
      case GROUP_CALL_STATE -> groupCalls.onState(n);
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
      avatarBtn.setGraphic(Avatars.create(name, me.userId(), 40));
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

  /** Bấm avatar: xem/sửa tên hiển thị, xem Gmail đã đăng ký. */
  private void showProfileDialog() {
    Dialog<ButtonType> d = new Dialog<>();
    d.initOwner(window());
    d.setTitle("Hồ sơ");
    TextField name = new TextField(myName);
    Label email = new Label(me.email() == null || me.email().isBlank() ? "(không có)" : me.email());
    email.setStyle("-fx-font-weight: bold;");
    VBox box = new VBox(6, Avatars.create(myName, me.userId(), 64), new Label("Tên hiển thị (1-100 ký tự)"), name, new Label("Gmail đã đăng ký"), email, new Label("Tên đăng nhập: @" + me.username()));
    box.setPadding(new Insets(8));
    box.setPrefWidth(320);
    d.getDialogPane().setContent(box);
    d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
    d.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> {
      String v = name.getText().trim();
      if (v.isEmpty() || v.equals(myName)) return;
      call(PacketType.PROFILE_UPDATE, Map.of("displayName", v), reply -> applyProfile(reply.payload()), null);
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
    Msg lastMine = null; // nhãn trạng thái (Đã gửi / Đã nhận / Đã xem) chỉ hiện ở tin cuối cùng của mình
    for (Msg x : msgs) if (x.senderId == me.userId() && !"SYSTEM".equals(x.type)) lastMine = x;
    Msg prev = null;
    for (Msg m : msgs) {
      String day = TimeUtil.dateDivider(m.timeMs, now, zone);
      boolean newDay = prev == null || !TimeUtil.dateDivider(prev.timeMs, now, zone).equals(day);
      if (newDay) {
        Label d = new Label(day);
        d.getStyleClass().add("date-divider");
        HBox box = new HBox(d);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(10, 0, 6, 0));
        msgBox.getChildren().add(box);
      }
      boolean groupedWithPrev = !newDay && prev != null && prev.senderId == m.senderId && m.timeMs - prev.timeMs <= GROUP_WINDOW_MS && !"SYSTEM".equals(prev.type);
      msgBox.getChildren().add(buildRow(m, !groupedWithPrev, m == lastMine));
      prev = m;
    }
    if (toBottom) Platform.runLater(() -> scroll.setVvalue(1.0));
  }

  /** Menu 6 Reaction bằng icon vector màu (không dùng emoji Unicode đen trắng của JavaFX). */
  private ContextMenu reactionMenu(Msg m) {
    ContextMenu menu = new ContextMenu();
    menu.getStyleClass().add("reaction-menu");
    for (String e : REACTIONS) {
      MenuItem item = new MenuItem();
      item.setGraphic(EmojiIcons.reaction(e, 26));
      item.setOnAction(ev -> toggleReaction(m, e));
      menu.getItems().add(item);
    }
    return menu;
  }

  private Node reactionBadge(Msg m, String emoji, int count) {
    Node icon = EmojiIcons.reaction(emoji, 14);
    Label n = new Label(String.valueOf(count));
    n.getStyleClass().add("reaction-count");
    HBox b = new HBox(3, icon != null ? icon : new Label(emoji), n);
    b.setAlignment(Pos.CENTER);
    b.getStyleClass().add("reaction-badge");
    String key = EmojiIcons.key(emoji);
    if (m.mine.stream().anyMatch(x -> java.util.Objects.equals(EmojiIcons.key(x), key) && key != null) || m.mine.contains(emoji)) b.getStyleClass().add("reaction-mine");
    b.setOnMouseClicked(ev -> toggleReaction(m, emoji));
    return b;
  }

  private Node buildRow(Msg m, boolean header, boolean showState) {
    if ("SYSTEM".equals(m.type)) {
      Label l = new Label(m.content);
      l.getStyleClass().add("system-msg");
      HBox r = new HBox(l);
      r.setAlignment(Pos.CENTER);
      r.setPadding(new Insets(6, 0, 6, 0));
      return r;
    }
    boolean mineMsg = m.senderId == me.userId();
    String sender = names.getOrDefault(m.senderId, m.senderName);
    String myDisplayName = me.displayName() != null && !me.displayName().isBlank() ? me.displayName() : me.username();

    Node content;
    boolean bare = false;
    if (m.up != null) {
      content = media.uploading(m.item, m.up, () -> m.up.cancel.set(true));
    } else if (m.item != null && m.item.id() != null) {
      content = media.build(m.item);
    } else if (THUMB_UP.equals(m.content.strip())) {
      content = EmojiIcons.reaction(THUMB_UP, 44); // 👍 vẽ vector màu, không để JavaFX vẽ đen trắng
      bare = true;
    } else {
      Label text = new Label(m.content);
      text.setWrapText(true);
      text.maxWidthProperty().bind(scroll.widthProperty().multiply(0.65).subtract(32));
      bare = EmojiText.isEmojiOnly(m.content);
      text.getStyleClass().add(bare ? "emoji-big" : "bubble-text");
      content = text;
    }
    Label time = new Label(TimeUtil.formatClock(m.timeMs, zone));
    time.getStyleClass().add("bubble-time");
    Tooltip tip = new Tooltip(TimeUtil.formatFull(m.timeMs, zone));
    Tooltip.install(time, tip);
    Tooltip.install(content, tip);
    HBox timeRow = new HBox(time);
    timeRow.setAlignment(Pos.CENTER_RIGHT);

    VBox bubble = new VBox(3);
    bubble.getStyleClass().addAll("bubble", mineMsg ? "bubble-mine" : "bubble-other");
    if (bare) bubble.getStyleClass().add("bubble-bare");
    if (m.item != null) bubble.getStyleClass().add("bubble-media");
    bubble.maxWidthProperty().bind(scroll.widthProperty().multiply(0.65));
    bubble.getChildren().addAll(content, timeRow);

    Label senderLbl = new Label(mineMsg ? "Bạn" : sender);
    senderLbl.getStyleClass().add(mineMsg ? "sender-name-mine" : "sender-name");

    VBox col = new VBox(3, senderLbl, bubble);
    col.setAlignment(mineMsg ? Pos.TOP_RIGHT : Pos.TOP_LEFT);
    if (!m.reactions.isEmpty()) {
      HBox badges = new HBox(4);
      m.reactions.forEach((emoji, count) -> badges.getChildren().add(reactionBadge(m, emoji, count)));
      col.getChildren().add(badges);
    }
    if (mineMsg && showState) {
      Label pill = new Label(stateLabel(m.state));
      pill.getStyleClass().add("state-pill");
      col.getChildren().add(pill);
    }

    ContextMenu menu = reactionMenu(m);
    bubble.setOnContextMenuRequested(ev -> menu.show(bubble, ev.getScreenX(), ev.getScreenY()));
    Button react = new Button();
    react.setGraphic(Icons.of(Icons.EMOJI, 16));
    react.getStyleClass().add("react-btn");
    react.setTooltip(new Tooltip("Thả cảm xúc"));
    react.setFocusTraversable(false);
    react.setOpacity(0);
    react.setOnAction(e -> menu.show(react, Side.TOP, 0, 0));
    VBox reactBox = new VBox(react);
    reactBox.setAlignment(Pos.CENTER);

    HBox row = new HBox(8);
    row.getStyleClass().add("bubble-sender-row");
    row.setPadding(new Insets(header ? 8 : 4, 0, 2, 0));
    if (mineMsg) {
      VBox avatarWrap = new VBox(Avatars.create(myDisplayName, me.userId(), 32));
      avatarWrap.setAlignment(Pos.TOP_CENTER);
      Region sp = new Region();
      HBox.setHgrow(sp, Priority.ALWAYS);
      row.getChildren().addAll(sp, reactBox, col, avatarWrap);
    } else {
      VBox avatarWrap = new VBox(Avatars.create(sender, m.senderId, 32));
      avatarWrap.setAlignment(Pos.TOP_CENTER);
      Region sp = new Region();
      HBox.setHgrow(sp, Priority.ALWAYS);
      row.getChildren().addAll(avatarWrap, col, reactBox, sp);
    }
    row.setOnMouseEntered(e -> react.setOpacity(1)); // chỉ hiện nút thả cảm xúc khi rê chuột vào hàng tin
    row.setOnMouseExited(e -> {
      if (!menu.isShowing()) react.setOpacity(0);
    });
    menu.setOnHidden(e -> react.setOpacity(row.isHover() ? 1 : 0));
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
    // [ÔN TẬP] Chỉ báo "đã xem" khi mở đúng hội thoại + cửa sổ đang focus + đang ở cuối
    if (c == null || c.id == 0 || !windowFocused || !viewingLatest) return;
    long last = 0;
    for (Msg m : msgs) if (m.senderId != me.userId() && m.id < Long.MAX_VALUE / 2) last = Math.max(last, m.id);
    if (last == 0) return;
    if (c.unread != 0) {
      c.unread = 0;
      convList.refresh();
      updateBadges();
    }
    // [ÔN TẬP] Đã báo rồi thì thôi (không spam)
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
      // [ÔN TẬP] Chỉ nâng trạng thái, không bao giờ hạ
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
    // [ÔN TẬP] Gửi TYPING_START tối đa 1 lần / 3 s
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
          // [ÔN TẬP] Mất gói STOP vẫn tự ẩn "đang soạn tin" sau 5 s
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
    if (lost) { // Server đã hủy cuộc gọi / phiên chia sẻ của mình khi đứt kết nối
      calls.onConnectionLost();
      groupCalls.onConnectionLost();
      shares.onConnectionLost();
    }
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
    refreshFriends();
    if (current != null && current.id != 0) {
      viewingLatest = true;
      isLoadingHistory.set(false);
      loadPage(null, true);
    }
  }
}
