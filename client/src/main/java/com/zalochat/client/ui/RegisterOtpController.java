package com.zalochat.client.ui;

import com.zalochat.client.ClientApp;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.Map;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import java.util.regex.Pattern;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.control.TextFormatter;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

/** Màn Đăng ký và màn nhập OTP. */
public final class RegisterOtpController {

  private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_]{4,30}$");
  private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

  private final ClientApp app;
  private Label otpError; // đặt bởi otpView, dùng cho gói đẩy muộn

  public RegisterOtpController(ClientApp app) {
    this.app = app;
  }

  public Parent registerView(String errorText) {
    Label brand = new Label("Tạo tài khoản");
    brand.getStyleClass().add("brand");
    Label sub = new Label("Mã xác thực OTP sẽ được gửi tới email của bạn");
    sub.getStyleClass().add("subtitle");
    Label error = ClientApp.message("error");
    error.setText(errorText == null ? "" : errorText);

    TextField username = new TextField();
    username.setPromptText("Tên đăng nhập (4-30 ký tự: chữ, số, _)");
    TextField displayName = new TextField();
    displayName.setPromptText("Tên hiển thị");
    TextField email = new TextField();
    email.setPromptText("Email");
    PasswordField password = new PasswordField();
    password.setPromptText("Mật khẩu (tối thiểu 8 ký tự)");
    PasswordField confirm = new PasswordField();
    confirm.setPromptText("Nhập lại mật khẩu");
    Button submit = ClientApp.primary("Đăng ký");
    Hyperlink back = new Hyperlink("Đã có tài khoản? Đăng nhập");
    back.setOnAction(e -> app.showLogin(null));

    Runnable go =
        () -> {
          String u = username.getText().trim();
          String d = displayName.getText().trim();
          String m = email.getText().trim();
          String p = password.getText();
          if (!USERNAME.matcher(u).matches()) error.setText("Tên đăng nhập gồm 4-30 ký tự chữ, số hoặc dấu gạch dưới");
          else if (d.isEmpty()) error.setText("Vui lòng nhập tên hiển thị");
          else if (!EMAIL.matcher(m).matches()) error.setText("Email không hợp lệ");
          else if (p.length() < 8) error.setText("Mật khẩu phải có ít nhất 8 ký tự");
          else if (!p.equals(confirm.getText())) error.setText("Mật khẩu nhập lại không khớp");
          else {
            error.setText("");
            submit.setDisable(true);
            Map<String, String> body = Map.of("username", u, "email", m, "displayName", d, "password", p);
            app.async(
                () -> app.request(PacketType.REGISTER_REQUEST, body),
                reply -> {
                  submit.setDisable(false);
                  if (reply.type() == PacketType.REGISTER_PENDING_OTP) app.showOtp(body);
                  else error.setText(ClientApp.errorMessage(reply));
                },
                ex -> {
                  submit.setDisable(false);
                  error.setText(ClientApp.describe(ex));
                });
          }
        };
    submit.setOnAction(e -> go.run());

    VBox card = new VBox(12, brand, sub, error, username, displayName, email, password, confirm, submit, back);
    return ClientApp.authRoot(card);
  }

  /** Cooldown giữa 2 lần gửi lại OTP. */
  static final int RESEND_COOLDOWN_SEC = 30;

  public Parent otpView(Map<String, String> registration) {
    String emailAddr = registration.get("email");
    Label brand = new Label("Xác thực email");
    brand.getStyleClass().add("brand");
    Label sub = new Label("Nhập mã OTP 6 số đã gửi tới " + emailAddr + " (hiệu lực 5 phút, tối đa 3 lần nhập sai)");
    sub.getStyleClass().add("subtitle");
    sub.setWrapText(true);
    otpError = ClientApp.message("error");

    TextField otp = new TextField();
    otp.setPromptText("______");
    otp.getStyleClass().add("otp");
    otp.setTextFormatter(new TextFormatter<String>(c -> c.getControlNewText().matches("\\d{0,6}") ? c : null));
    Button confirm = ClientApp.primary("Xác nhận");
    Hyperlink back = new Hyperlink("Quay lại đăng ký");
    back.setOnAction(e -> app.showRegister(null));

    // "Gửi lại mã OTP": gửi lại REGISTER_REQUEST với thông tin đang giữ; mã vừa gửi nên bắt đầu đếm ngược ngay.
    Button resend = new Button();
    int[] left = {RESEND_COOLDOWN_SEC};
    Timeline cooldown = new Timeline();
    Runnable startCooldown =
        () -> {
          left[0] = RESEND_COOLDOWN_SEC;
          resend.setDisable(true);
          resend.setText("Gửi lại mã OTP (" + left[0] + "s)");
          cooldown.stop();
          cooldown.getKeyFrames().setAll(
              new KeyFrame(Duration.seconds(1), ev -> {
                if (--left[0] <= 0) {
                  resend.setText("Gửi lại mã OTP");
                  resend.setDisable(false);
                } else {
                  resend.setText("Gửi lại mã OTP (" + left[0] + "s)");
                }
              }));
          cooldown.setCycleCount(RESEND_COOLDOWN_SEC);
          cooldown.playFromStart();
        };
    startCooldown.run();
    resend.setOnAction(
        e -> {
          otpError.setText("");
          resend.setDisable(true);
          app.async(
              () -> app.request(PacketType.REGISTER_REQUEST, registration),
              reply -> {
                if (reply.type() == PacketType.REGISTER_PENDING_OTP) {
                  otpError.setText("Đã gửi lại mã OTP tới " + emailAddr);
                  startCooldown.run();
                } else {
                  otpError.setText(ClientApp.errorMessage(reply));
                  resend.setDisable(false);
                }
              },
              ex -> {
                otpError.setText(ClientApp.describe(ex));
                resend.setDisable(false);
              });
        });

    Label err = otpError;
    confirm.setOnAction(
        e -> {
          String code = otp.getText();
          if (code.length() != 6) {
            err.setText("Mã OTP gồm 6 chữ số");
            return;
          }
          err.setText("");
          confirm.setDisable(true);
          Map<String, String> body = Map.of("email", emailAddr, "otp", code);
          app.async(
              () -> app.request(PacketType.VERIFY_OTP_REQUEST, body),
              reply -> {
                confirm.setDisable(false);
                if (reply.type() == PacketType.VERIFY_OTP_OK) app.showLogin("Xác thực thành công! Hãy đăng nhập.");
                else err.setText(ClientApp.errorMessage(reply));
              },
              ex -> {
                confirm.setDisable(false);
                err.setText(ClientApp.describe(ex));
              });
        });

    VBox card = new VBox(14, brand, sub, otp, err, confirm, resend, back);
    return ClientApp.authRoot(card);
  }

  /** Gói đẩy muộn: gửi mail thất bại → quay về màn Đăng ký. */
  public void onPush(Packet p) {
    if (p.type() == PacketType.ERROR && ErrorCode.ERR_MAIL_001.name().equals(p.payload().path("code").asText())) {
      app.showRegister(ClientApp.errorMessage(p));
    }
  }
}
