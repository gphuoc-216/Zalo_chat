package com.zalochat.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.media.AudioPlaybackManager;
import com.zalochat.client.network.TlsBinaryClient;
import com.zalochat.client.network.TlsControlClient;
import com.zalochat.client.ui.ChatMainController;
import com.zalochat.client.ui.LoginController;
import com.zalochat.client.ui.RegisterOtpController;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javax.net.ssl.SSLException;

/** Điều hướng màn hình + sở hữu kết nối TLS tới server. Mọi I/O mạng chạy trên executor nền. */
public class ClientApp extends Application implements TlsControlClient.Listener {

  public record UserInfo(long userId, String username, String displayName, long serverTimeMs, String email) {}

  private final ExecutorService executor =
      Executors.newCachedThreadPool(
          r -> {
            Thread t = new Thread(r, "client-bg");
            t.setDaemon(true);
            return t;
          });
  private Stage stage;
  private volatile TlsControlClient client;
  private volatile Consumer<Packet> pushHandler = p -> {};
  private volatile boolean loggedIn;
  private volatile ChatMainController chat;
  /** Giữ trong RAM (không ghi đĩa/log) để tự đăng nhập lại sau khi mất kết nối; xóa khi đăng xuất/bị đá/bị từ chối. */
  private volatile String credUser;
  private volatile String credPass;
  private final AtomicBoolean reconnecting = new AtomicBoolean(false);
  private final String host = env("CHAT_HOST", "localhost");
  private final int port = Integer.parseInt(env("CHAT_PORT", "5000"));
  private final int mediaPort = Integer.parseInt(env("CHAT_MEDIA_PORT", "5001"));
  /** transferToken (Port 5001) — chỉ giữ trong RAM, không ghi log/đĩa. Dạng userId.expiresAtMs.hmac. */
  private final Object tokenLock = new Object();
  private volatile String transferToken;
  private volatile long tokenExpMs;

  public static void main(String[] args) {
    launch(args);
  }

  @Override
  public void start(Stage stage) {
    this.stage = stage;
    stage.setTitle("ZaloChat");
    showLogin(null);
    stage.show();
  }

  @Override
  public void stop() {
    disposeChat();
    AudioPlaybackManager.get().stopAll();
    closeClient();
    executor.shutdownNow();
  }

  // ------------------------------------------------------------- navigation

  /** Rời màn hình chat: đóng mọi socket UDP LAN (kể cả khi bị đá / mất kết nối / đăng xuất). */
  private void disposeChat() {
    ChatMainController c = chat;
    if (c != null) c.dispose();
  }

  public void showLogin(String notice) {
    disposeChat();
    setScreen(new LoginController(this).view(notice), 460, 560, p -> {});
  }

  public void showRegister(String error) {
    disposeChat();
    setScreen(new RegisterOtpController(this).registerView(error), 460, 700, p -> {});
  }

  /** @param registration thông tin đăng ký đang giữ tạm (chỉ trong RAM) để "Gửi lại mã OTP" gửi lại REGISTER_REQUEST. */
  public void showOtp(java.util.Map<String, String> registration) {
    disposeChat();
    RegisterOtpController c = new RegisterOtpController(this);
    setScreen(c.otpView(registration), 460, 560, c::onPush);
  }

  public void showMain(UserInfo user) {
    ChatMainController ui = new ChatMainController(this);
    chat = ui;
    setScreen(ui.view(user), 1200, 720, ui::onPush);
    loggedIn = true;
    startHeartbeat();
  }

  /** Gọi sau khi LOGIN_RESULT thành công để có thể tự đăng nhập lại khi mất kết nối. */
  public void rememberCredentials(String username, String password) {
    credUser = username;
    credPass = password;
  }

  /** Lưu transferToken nhận từ LOGIN_RESULT / TOKEN_REFRESH_RESULT (null = xóa). */
  public void setTransferToken(String token) {
    synchronized (tokenLock) {
      transferToken = token;
      long exp = 0;
      if (token != null) {
        String[] parts = token.split("\\.");
        if (parts.length == 3) {
          try {
            exp = Long.parseLong(parts[1]);
          } catch (NumberFormatException e) {
            exp = 0;
          }
        }
      }
      tokenExpMs = exp;
    }
  }

  /** Blocking — luồng nền. Tự gọi TOKEN_REFRESH_REQUEST khi token sắp hết hạn (còn < 60 s) hoặc khi forceRefresh. */
  public String transferToken(boolean forceRefresh) throws Exception {
    synchronized (tokenLock) {
      if (!forceRefresh && transferToken != null && tokenExpMs - System.currentTimeMillis() > 60_000) return transferToken;
      Packet r = request(PacketType.TOKEN_REFRESH_REQUEST, Map.of());
      if (r.type() != PacketType.TOKEN_REFRESH_RESULT) throw new IOException(errorMessage(r));
      setTransferToken(r.payload().get("transferToken").asText());
      return transferToken;
    }
  }

  /** Client Port 5001 (TLS, chỉ tin server.crt). */
  public TlsBinaryClient media() throws IOException {
    return new TlsBinaryClient(host, mediaPort, trustedCertPath(), this::transferToken);
  }

  public ExecutorService executor() {
    return executor;
  }

  private void clearSession() {
    setTransferToken(null);
    credUser = null;
    credPass = null;
    reconnecting.set(false);
    disposeChat(); // trước khi bỏ tham chiếu: đóng socket UDP LAN khi đăng xuất / bị đá / bị từ chối
    chat = null;
  }

  private void startHeartbeat() {
    TlsControlClient c = client;
    if (c == null) return;
    c.startHeartbeat(
        serverMs ->
            Platform.runLater(
                () -> {
                  ChatMainController ui = chat;
                  if (ui != null) ui.updateClockOffset(serverMs); // F11: bù lại lệch đồng hồ mỗi lần PONG
                }));
  }

  /** Gửi gói không chờ phản hồi (typing, receipt). Không chặn; bỏ qua nếu đang mất kết nối. */
  public void fire(PacketType type, Object payload) {
    TlsControlClient c = client;
    if (c != null && c.isOpen()) c.send(type, payload);
  }

  public void logout() {
    TlsControlClient c = client;
    client = null;
    clearSession();
    AudioPlaybackManager.get().stopAll();
    if (c != null) c.send(PacketType.LOGOUT_REQUEST, Map.of()).whenComplete((v, e) -> c.close());
    showLogin(null);
  }

  private void setScreen(Parent root, double w, double h, Consumer<Packet> push) {
    pushHandler = push;
    loggedIn = false;
    Scene scene = new Scene(root, w, h);
    scene.getStylesheets().add(getClass().getResource("/zalochat.css").toExternalForm());
    stage.setScene(scene);
    stage.sizeToScene();
    stage.centerOnScreen();
  }

  // ---------------------------------------------------------------- network

  /** Chạy tác vụ chặn trên luồng nền, trả kết quả về FX thread. */
  public <T> void async(Callable<T> task, Consumer<T> ok, Consumer<Throwable> fail) {
    executor.execute(
        () -> {
          try {
            T r = task.call();
            Platform.runLater(() -> ok.accept(r));
          } catch (Throwable e) {
            Platform.runLater(() -> fail.accept(e));
          }
        });
  }

  /** Blocking — chỉ gọi từ {@link #async}. Tự kết nối (hoặc kết nối lại) khi cần. */
  public Packet request(PacketType type, Object payload) throws Exception {
    if (reconnecting.get()) throw new IOException("Mất kết nối - đang kết nối lại"); // tránh mở kết nối chưa đăng nhập chen vào vòng reconnect
    TlsControlClient c = connect();
    try {
      return c.request(type, payload).get(25, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw e.getCause() instanceof Exception ex ? ex : e;
    }
  }

  private synchronized TlsControlClient connect() throws IOException {
    TlsControlClient c = client;
    if (c != null && c.isOpen()) return c;
    c = TlsControlClient.connect(host, port, trustedCertPath(), this);
    client = c;
    return c;
  }

  private void closeClient() {
    TlsControlClient c = client;
    client = null;
    if (c != null) c.close();
  }

  @Override
  public void onPush(TlsControlClient source, Packet p) {
    if (source != client) return;
    if (p.type() == PacketType.FORCE_LOGOUT) {
      String reason = p.payload() != null ? p.payload().path("reason").asText("Bạn đã bị đăng xuất") : "Bạn đã bị đăng xuất";
      clearSession();
      closeClient();
      Platform.runLater(() -> showLogin(reason));
    } else {
      Platform.runLater(() -> pushHandler.accept(p));
    }
  }

  @Override
  public void onDisconnected(TlsControlClient source) {
    if (source != client) return; // đóng chủ động / đã thay bằng kết nối mới
    client = null;
    if (!loggedIn) return;
    if (credUser == null) {
      Platform.runLater(
          () -> {
            if (loggedIn) showLogin("Mất kết nối tới máy chủ. Vui lòng đăng nhập lại.");
          });
      return;
    }
    // [ÔN TẬP] Chỉ 1 vòng reconnect được chạy
    if (!reconnecting.compareAndSet(false, true)) return;
    Platform.runLater(
        () -> {
          ChatMainController ui = chat;
          // [ÔN TẬP] Hiện thanh đỏ "Mất kết nối"
          if (ui != null) ui.setConnectionLost(true);
        });
    // [ÔN TẬP] Chạy vòng thử lại ở luồng nền (không đơ giao diện)
    executor.execute(this::reconnectLoop);
  }

  /** Auto-Reconnect: chờ 2s → 4s → 8s → 16s → tối đa 30s giữa các lần thử; thành công thì đồng bộ lại tin bị lỡ. */
  private void reconnectLoop() {
    // [ÔN TẬP] Lần đầu chờ 2 s
    long delayMs = 2_000;
    try {
      while (loggedIn && reconnecting.get()) {
        // [ÔN TẬP] Chờ trước khi thử
        Thread.sleep(delayMs);
        if (!loggedIn || !reconnecting.get()) return;
        try {
          TlsControlClient c = connect();
          // [ÔN TẬP] Kết nối lại + tự đăng nhập lại (mật khẩu chỉ giữ trong RAM)
          Packet r = c.request(PacketType.LOGIN_REQUEST, Map.of("username", credUser, "password", credPass)).get(25, TimeUnit.SECONDS);
          if (r.type() == PacketType.LOGIN_RESULT) {
            setTransferToken(r.payload().path("transferToken").asText(null));
            reconnecting.set(false);
            startHeartbeat();
            long serverMs = r.payload().path("serverTimeMs").asLong();
            Platform.runLater(
                () -> {
                  ChatMainController ui = chat;
                  // [ÔN TẬP] Báo UI: tải lại hội thoại + tin bị lỡ
                  if (ui != null) ui.onReconnected(serverMs);
                });
            return;
          }
          String msg = errorMessage(r); // máy chủ từ chối (đổi mật khẩu, bị khóa...) → không thử mãi
          clearSession();
          closeClient();
          Platform.runLater(() -> showLogin(msg));
          return;
        } catch (ExecutionException | IOException | TimeoutException e) {
          closeClient();
          // [ÔN TẬP] Thất bại: gấp đôi thời gian chờ, tối đa 30 s (exponential backoff)
          delayMs = Math.min(delayMs * 2, 30_000);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static Path trustedCertPath() throws IOException {
    String env = System.getenv("CHAT_SERVER_CERT");
    if (env != null) return Path.of(env);
    // javafx:run có thể chạy ở thư mục gốc hoặc thư mục client/
    for (String c : List.of("client/certs/server.crt", "certs/server.crt", "../client/certs/server.crt")) {
      if (Files.exists(Path.of(c))) return Path.of(c);
    }
    throw new IOException("Không tìm thấy client/certs/server.crt (chạy scripts/gen-certs.bat)");
  }

  private static String env(String k, String def) {
    String v = System.getenv(k);
    return v != null && !v.isBlank() ? v : def;
  }

  // ------------------------------------------------------------ UI helpers

  public static String errorMessage(Packet reply) {
    JsonNode p = reply.payload();
    return p == null ? "Lỗi không xác định" : p.path("message").asText("Lỗi không xác định");
  }

  public static String describe(Throwable t) {
    if (t instanceof SSLException) return "Chứng chỉ máy chủ không hợp lệ hoặc không tin cậy (ERR_TLS_001)";
    if (t instanceof ConnectException) return "Không kết nối được máy chủ";
    if (t instanceof TimeoutException) return "Máy chủ không phản hồi";
    if (t instanceof IOException) return "Lỗi kết nối: " + t.getMessage();
    return "Lỗi: " + t.getMessage();
  }

  /** Label thông báo: tự ẩn khi rỗng. */
  public static Label message(String styleClass) {
    Label l = new Label();
    l.getStyleClass().add(styleClass);
    l.setWrapText(true);
    l.setMaxWidth(Double.MAX_VALUE);
    l.managedProperty().bind(l.visibleProperty());
    l.visibleProperty().bind(l.textProperty().isNotEmpty());
    return l;
  }

  public static Button primary(String text) {
    Button b = new Button(text);
    b.getStyleClass().add("primary");
    b.setMaxWidth(Double.MAX_VALUE);
    b.setDefaultButton(true);
    return b;
  }

  public static StackPane authRoot(VBox card) {
    card.getStyleClass().add("card");
    card.setMaxWidth(380);
    card.setAlignment(Pos.CENTER_LEFT);
    StackPane root = new StackPane(card);
    root.getStyleClass().add("auth-root");
    return root;
  }
}