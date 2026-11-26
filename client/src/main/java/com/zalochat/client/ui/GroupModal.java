package com.zalochat.client.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.client.ClientApp;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import javafx.animation.PauseTransition;
import javafx.collections.FXCollections;
import javafx.collections.transformation.FilteredList;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import javafx.util.Duration;

/** Hộp thoại tạo nhóm (GROUP_CREATE) và quản lý thành viên (GROUP_ADD_MEMBER / GROUP_REMOVE_MEMBER / GROUP_LEAVE). */
public final class GroupModal {

  public record MemberInfo(long userId, String username, String displayName, String role) {}

  private record Hit(long userId, String username, String displayName) {}

  /** Một người bạn trong danh sách tick chọn; email dùng cho ô lọc. */
  private record Friend(long userId, String username, String displayName, String email) {
    boolean matches(String q) {
      return displayName.toLowerCase(Locale.ROOT).contains(q) || username.toLowerCase(Locale.ROOT).contains(q) || email.toLowerCase(Locale.ROOT).contains(q);
    }
  }

  /** Danh sách bạn bè có CheckBox; {@code chosen} (userId → tên) là nguồn sự thật cho việc đã tick. */
  private record FriendPicker(VBox node, Runnable refresh) {}

  private GroupModal() {}

  // ------------------------------------------------------------------ create

  /** @param onDone gọi trên FX thread sau khi server xác nhận GROUP_CREATED. */
  public static void showCreate(ClientApp app, Window owner, Runnable onDone) {
    Dialog<Void> dlg = new Dialog<>();
    dlg.initOwner(owner);
    dlg.setTitle("Tạo nhóm");
    TextField name = new TextField();
    name.setPromptText("Tên nhóm (1-100 ký tự)");
    Label error = ClientApp.message("error");
    Map<Long, String> chosen = new LinkedHashMap<>();
    FlowPane chips = new FlowPane(6, 6);
    ListView<Hit> results = new ListView<>();
    results.setPrefHeight(90);
    TextField search = searchBox(app, results);
    FriendPicker[] picker = new FriendPicker[1];

    Runnable redrawChips =
        () -> {
          chips.getChildren().clear();
          chosen.forEach(
              (id, label) -> {
                Button chip = new Button(label + "  ✕");
                chip.getStyleClass().add("chip");
                chip.setOnAction(e -> {
                  chosen.remove(id);
                  chips.getChildren().remove(chip);
                  picker[0].refresh().run(); // bỏ tick bên danh sách bạn bè
                });
                chips.getChildren().add(chip);
              });
        };
    picker[0] = friendPicker(app, Set.of(), chosen, redrawChips);
    results.setOnMouseClicked(
        e -> {
          Hit h = results.getSelectionModel().getSelectedItem();
          if (h != null && chosen.putIfAbsent(h.userId(), h.displayName()) == null) redrawChips.run();
        });

    ButtonType create = new ButtonType("Tạo nhóm", ButtonBar.ButtonData.OK_DONE);
    dlg.getDialogPane().getButtonTypes().addAll(create, ButtonType.CANCEL);
    dlg.getDialogPane().setContent(
        content(
            new Label("Tên nhóm"), name,
            new Label("Chọn bạn bè (tick ít nhất 2 người)"), picker[0].node(),
            new Label("Thêm người ngoài danh sách bạn (không bắt buộc)"), search, results,
            chips, error));
    dlg.getDialogPane().lookupButton(create).addEventFilter(
        ActionEvent.ACTION,
        e -> {
          e.consume(); // đóng hộp thoại khi server trả lời
          String n = name.getText().trim();
          if (n.isEmpty() || n.codePointCount(0, n.length()) > 100) {
            error.setText("Tên nhóm phải từ 1-100 ký tự");
          } else if (chosen.size() < 2) {
            error.setText("Cần chọn ít nhất 2 người (nhóm tối thiểu 3 thành viên)");
          } else {
            error.setText("");
            Map<String, Object> body = Map.of("name", n, "memberIds", new ArrayList<>(chosen.keySet()));
            app.async(
                () -> app.request(PacketType.GROUP_CREATE, body),
                reply -> {
                  if (reply.type() == PacketType.GROUP_CREATED) {
                    dlg.close();
                    onDone.run();
                  } else {
                    error.setText(ClientApp.errorMessage(reply));
                  }
                },
                ex -> error.setText(ClientApp.describe(ex)));
          }
        });
    dlg.show();
  }

  // ------------------------------------------------------------------ manage

  /** @param onChanged gọi trên FX thread sau khi server xác nhận một thay đổi (dialog đã đóng). */
  public static void showManage(
      ClientApp app, Window owner, long convId, String groupName, List<MemberInfo> members, long myId, Runnable onChanged) {
    Dialog<Void> dlg = new Dialog<>();
    dlg.initOwner(owner);
    dlg.setTitle("Thành viên nhóm: " + groupName);
    String myRole = members.stream().filter(m -> m.userId() == myId).map(MemberInfo::role).findFirst().orElse("MEMBER");
    boolean manager = !myRole.equals("MEMBER");
    Label error = ClientApp.message("error");

    Consumer<Packet2> act =
        a ->
            app.async(
                () -> app.request(a.type, a.body),
                reply -> {
                  if (reply.type() == PacketType.GROUP_MEMBER_UPDATED) {
                    dlg.close();
                    onChanged.run();
                  } else {
                    error.setText(ClientApp.errorMessage(reply));
                  }
                },
                ex -> error.setText(ClientApp.describe(ex)));

    VBox list = new VBox(6);
    for (MemberInfo m : members) {
      Label l = new Label(m.displayName() + " (@" + m.username() + ")" + (m.role().equals("MEMBER") ? "" : "  [" + m.role() + "]"));
      Region spacer = new Region();
      HBox.setHgrow(spacer, Priority.ALWAYS);
      HBox row = new HBox(8, Avatars.create(m.displayName(), m.userId(), 28), l, spacer);
      row.setAlignment(Pos.CENTER_LEFT);
      boolean canRemove = manager && m.userId() != myId && !m.role().equals("OWNER") && (!m.role().equals("ADMIN") || myRole.equals("OWNER"));
      if (canRemove) {
        Button rm = new Button("Xóa");
        rm.getStyleClass().add("danger");
        rm.setOnAction(e -> act.accept(new Packet2(PacketType.GROUP_REMOVE_MEMBER, Map.of("conversationId", convId, "targetUserId", m.userId()))));
        row.getChildren().add(rm);
      }
      list.getChildren().add(row);
    }
    javafx.scene.control.ScrollPane sp = new javafx.scene.control.ScrollPane(list);
    sp.setFitToWidth(true);
    sp.setPrefHeight(160);

    VBox box = content(new Label(members.size() + " thành viên"), sp);
    if (manager) {
      Map<Long, String> chosen = new LinkedHashMap<>();
      Set<Long> already = new java.util.HashSet<>();
      members.forEach(m -> already.add(m.userId()));
      Button addChosen = new Button("Thêm người đã chọn");
      addChosen.getStyleClass().add("primary-small");
      addChosen.setDisable(true);
      FriendPicker picker = friendPicker(app, already, chosen, () -> addChosen.setDisable(chosen.isEmpty()));
      addChosen.setOnAction(
          e -> {
            addChosen.setDisable(true);
            List<Long> ids = new ArrayList<>(chosen.keySet());
            app.async(
                () -> {
                  Packet last = null;
                  for (long id : ids) { // lần lượt từng người; dừng ở lỗi đầu tiên
                    last = app.request(PacketType.GROUP_ADD_MEMBER, Map.of("conversationId", convId, "targetUserId", id));
                    if (last.type() != PacketType.GROUP_MEMBER_UPDATED) break;
                  }
                  return last;
                },
                reply -> {
                  onChanged.run();
                  if (reply != null && reply.type() == PacketType.GROUP_MEMBER_UPDATED) dlg.close();
                  else {
                    error.setText(reply == null ? "" : ClientApp.errorMessage(reply));
                    addChosen.setDisable(chosen.isEmpty());
                  }
                },
                ex -> {
                  error.setText(ClientApp.describe(ex));
                  addChosen.setDisable(chosen.isEmpty());
                });
          });

      ListView<Hit> results = new ListView<>();
      results.setPrefHeight(70);
      TextField search = searchBox(app, results);
      results.setOnMouseClicked(
          e -> {
            Hit h = results.getSelectionModel().getSelectedItem();
            if (h != null) act.accept(new Packet2(PacketType.GROUP_ADD_MEMBER, Map.of("conversationId", convId, "targetUserId", h.userId())));
          });
      box.getChildren().addAll(new Label("Thêm bạn bè vào nhóm (tick để chọn)"), picker.node(), addChosen, new Label("Hoặc thêm người ngoài danh sách bạn"), search, results);
    }
    Button leave = new Button("Rời nhóm");
    leave.getStyleClass().add("danger");
    leave.setOnAction(e -> act.accept(new Packet2(PacketType.GROUP_LEAVE, Map.of("conversationId", convId))));
    box.getChildren().addAll(error, leave);
    dlg.getDialogPane().setContent(box);
    dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
    dlg.show();
  }

  private record Packet2(PacketType type, Object body) {}

  // ----------------------------------------------------------------- helpers

  private static VBox content(javafx.scene.Node... nodes) {
    VBox box = new VBox(8, nodes);
    box.setPadding(new Insets(8));
    box.setPrefWidth(400);
    return box;
  }

  /**
   * Danh sách bạn bè (FRIEND_LIST_FETCH) với CheckBox + ô lọc theo tên/Gmail. Tick/bỏ tick cập nhật {@code chosen} rồi gọi {@code onChange}.
   * {@code exclude}: userId không hiện (vd. đã ở trong nhóm).
   */
  private static FriendPicker friendPicker(ClientApp app, Set<Long> exclude, Map<Long, String> chosen, Runnable onChange) {
    TextField filter = new TextField();
    filter.setPromptText("Lọc bạn bè theo tên hoặc Gmail");
    FilteredList<Friend> shown = new FilteredList<>(FXCollections.observableArrayList());
    ListView<Friend> lv = new ListView<>(shown);
    lv.setPrefHeight(150);
    lv.setPlaceholder(new Label("Chưa có bạn bè nào — hãy kết bạn ở tab Danh bạ"));
    lv.setCellFactory(
        x -> new ListCell<>() {
          @Override
          protected void updateItem(Friend f, boolean empty) {
            super.updateItem(f, empty);
            if (empty || f == null) {
              setGraphic(null);
              return;
            }
            CheckBox cb = new CheckBox(f.displayName() + "  (" + (f.email().isBlank() ? "@" + f.username() : f.email()) + ")");
            cb.setSelected(chosen.containsKey(f.userId()));
            cb.setOnAction(e -> {
              if (cb.isSelected()) chosen.putIfAbsent(f.userId(), f.displayName());
              else chosen.remove(f.userId());
              onChange.run();
            });
            setGraphic(cb);
          }
        });
    filter.textProperty().addListener((o, a, b) -> {
      String q = b.trim().toLowerCase(Locale.ROOT);
      shown.setPredicate(f -> q.isEmpty() || f.matches(q));
    });
    app.async(
        () -> app.request(PacketType.FRIEND_LIST_FETCH, Map.of()),
        reply -> {
          if (reply.type() != PacketType.FRIEND_LIST_RESULT) return;
          List<Friend> all = new ArrayList<>();
          for (JsonNode f : reply.payload().path("friends")) {
            long id = f.get("userId").asLong();
            if (!exclude.contains(id)) all.add(new Friend(id, f.get("username").asText(), f.get("displayName").asText(), f.path("email").asText("")));
          }
          ((javafx.collections.ObservableList<Friend>) shown.getSource()).setAll(all);
        },
        ex -> { /* không tải được bạn bè: vẫn còn ô tìm người ngoài danh sách */ });
    return new FriendPicker(new VBox(6, filter, lv), lv::refresh);
  }

  /** Ô tìm user (USER_SEARCH, trễ 300ms sau lần gõ cuối) đổ kết quả vào list. */
  private static TextField searchBox(ClientApp app, ListView<Hit> results) {
    TextField search = new TextField();
    search.setPromptText("Tìm theo tên hoặc tên đăng nhập");
    results.setCellFactory(
        lv -> new ListCell<>() {
          @Override
          protected void updateItem(Hit h, boolean empty) {
            super.updateItem(h, empty);
            setText(empty || h == null ? null : h.displayName() + " (@" + h.username() + ")");
          }
        });
    PauseTransition debounce = new PauseTransition(Duration.millis(300));
    search.textProperty().addListener((o, a, b) -> debounce.playFromStart());
    debounce.setOnFinished(
        e -> {
          String kw = search.getText().trim();
          if (kw.isEmpty()) {
            results.getItems().clear();
            return;
          }
          app.async(
              () -> app.request(PacketType.USER_SEARCH, Map.of("keyword", kw)),
              reply -> {
                results.getItems().clear();
                if (reply.type() != PacketType.USER_SEARCH_RESULT) return;
                for (JsonNode u : reply.payload().path("users")) {
                  results.getItems().add(new Hit(u.get("userId").asLong(), u.get("username").asText(), u.get("displayName").asText()));
                }
              },
              ex -> results.getItems().clear());
        });
    return search;
  }
}
