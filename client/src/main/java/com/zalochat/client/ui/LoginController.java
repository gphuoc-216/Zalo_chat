package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.shared.protocol.PacketType;
import java.util.Map;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;

public final class LoginController {

  private final ClientApp app;

  public LoginController(ClientApp app) {
    this.app = app;
  }

  public Parent view(String notice) {
    Label brand = new Label("ZaloChat");
    brand.getStyleClass().add("brand");
    Label sub = new Label("Đăng nhập để trò chuyện cùng bạn bè");
    sub.getStyleClass().add("subtitle");
    Label noticeLbl = ClientApp.message("notice");
    noticeLbl.setText(notice == null ? "" : notice);
    Label error = ClientApp.message("error");

    TextField username = new TextField();
    username.setPromptText("Tên đăng nhập");
    PasswordField password = new PasswordField();
    password.setPromptText("Mật khẩu");
    Button login = ClientApp.primary("Đăng nhập");
    Hyperlink register = new Hyperlink("Chưa có tài khoản? Đăng ký ngay");
    register.setOnAction(e -> app.showRegister(null));

    Runnable submit =
        () -> {
          String u = username.getText().trim();
          String p = password.getText();
          if (u.isEmpty() || p.isEmpty()) {
            error.setText("Vui lòng nhập tên đăng nhập và mật khẩu");
            return;
          }
          error.setText("");
          login.setDisable(true);
          Map<String, String> body = Map.of("username", u, "password", p);
          app.async(
              () -> app.request(PacketType.LOGIN_REQUEST, body),
              reply -> {
                login.setDisable(false);
                if (reply.type() == PacketType.LOGIN_RESULT) {
                  JsonNode n = reply.payload();
                  app.rememberCredentials(u, p);
                  app.setTransferToken(n.path("transferToken").asText(null));
                  app.showMain(new ClientApp.UserInfo(n.get("userId").asLong(), n.get("username").asText(), n.get("displayName").asText(), n.get("serverTimeMs").asLong(), n.path("email").asText("")));
                } else {
                  error.setText(ClientApp.errorMessage(reply));
                }
              },
              ex -> {
                login.setDisable(false);
                error.setText(ClientApp.describe(ex));
              });
        };
    login.setOnAction(e -> submit.run());
    password.setOnAction(e -> submit.run());

    VBox card = new VBox(14, brand, sub, noticeLbl, username, password, error, login, register);
    return ClientApp.authRoot(card);
  }
}
