package com.zalochat.shared.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zalochat.shared.util.JsonUtil;
import com.zalochat.shared.util.TimeUtil;
import java.nio.charset.StandardCharsets;

/** Envelope NDJSON của Port 5000: { requestId, type, timestamp, payload } (docs/API-CONTRACTS.md §1.1). */
public record Packet(String requestId, PacketType type, long timestamp, JsonNode payload) {

  /** Tối đa 1 dòng JSON = 64 KB; vượt quá → server trả ERR_CHAT_002. */
  public static final int MAX_FRAME_BYTES = 65_536;

  public static Packet of(String requestId, PacketType type, Object payload) {
    return new Packet(requestId, type, TimeUtil.nowMs(), JsonUtil.toTree(payload));
  }

  /** Gói ERROR chuẩn, trả về cùng requestId của request lỗi. */
  public static Packet error(String requestId, ErrorCode code, String message) {
    ObjectNode p = JsonUtil.MAPPER.createObjectNode();
    p.put("code", code.name());
    p.put("message", message != null ? message : code.defaultMessage());
    return new Packet(requestId, PacketType.ERROR, TimeUtil.nowMs(), p);
  }

  /** @throws IllegalArgumentException JSON lỗi, type không biết hoặc quá 64 KB (server map sang ERR_CHAT_002). */
  public static Packet parse(String line) {
    if (line.getBytes(StandardCharsets.UTF_8).length > MAX_FRAME_BYTES) {
      throw new IllegalArgumentException("Frame exceeds 64 KB");
    }
    Packet p = JsonUtil.fromJson(line, Packet.class);
    if (p.type() == null) {
      throw new IllegalArgumentException("Missing packet type");
    }
    return p;
  }

  /** Một dòng JSON, KHÔNG kèm '\n' (lớp ghi socket tự thêm delimiter). */
  public String toJson() {
    return JsonUtil.toJson(this);
  }
}
