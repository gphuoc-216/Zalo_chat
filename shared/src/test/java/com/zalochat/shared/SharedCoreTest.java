package com.zalochat.shared;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zalochat.shared.protocol.BinaryHeader;
import com.zalochat.shared.protocol.BinaryHeader.OpCode;
import com.zalochat.shared.protocol.ErrorCode;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import com.zalochat.shared.util.HashUtil;
import com.zalochat.shared.util.JsonUtil;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SharedCoreTest {

  @Test
  void packetRoundTripKeepsUnicodeOnOneLine() {
    String json = Packet.of("r1", PacketType.P2P_MSG_SEND, Map.of("content", "Chào\nbạn 😂")).toJson();
    assertFalse(json.contains("\n"), "NDJSON: phải là đúng 1 dòng");
    Packet p = Packet.parse(json);
    assertEquals(PacketType.P2P_MSG_SEND, p.type());
    assertEquals("Chào\nbạn 😂", p.payload().get("content").asText());
  }

  @Test
  void errorPacketUsesCodeName() {
    Packet e = Packet.error("r2", ErrorCode.ERR_AUTH_002, null);
    assertEquals(PacketType.ERROR, e.type());
    assertEquals("ERR_AUTH_002", e.payload().get("code").asText());
  }

  @Test
  void parseRejectsBadInput() {
    assertThrows(IllegalArgumentException.class, () -> Packet.parse("{not json"));
    assertThrows(IllegalArgumentException.class, () -> Packet.parse("{\"type\":\"NOT_A_TYPE\"}"));
    String big = "{\"type\":\"PING\",\"payload\":{\"x\":\"" + "a".repeat(Packet.MAX_FRAME_BYTES) + "\"}}";
    assertThrows(IllegalArgumentException.class, () -> Packet.parse(big));
  }

  @Test
  void binaryHeaderRoundTripAndRejects() throws IOException {
    ObjectNode h = JsonUtil.MAPPER.createObjectNode().put("attachmentId", "abc").put("offset", 0);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    new BinaryHeader(OpCode.DOWNLOAD, h).writeTo(out);
    BinaryHeader back = BinaryHeader.readFrom(new ByteArrayInputStream(out.toByteArray()));
    assertEquals(OpCode.DOWNLOAD, back.opCode());
    assertEquals("abc", back.json().get("attachmentId").asText());

    byte[] bad = out.toByteArray();
    bad[0] = 0;
    assertThrows(IOException.class, () -> BinaryHeader.readFrom(new ByteArrayInputStream(bad)));
    ObjectNode huge = JsonUtil.MAPPER.createObjectNode().put("x", "a".repeat(BinaryHeader.MAX_HEADER_LEN));
    assertThrows(IOException.class, () -> new BinaryHeader(OpCode.UPLOAD, huge).writeTo(new ByteArrayOutputStream()));
  }

  @Test
  void hashing() throws IOException {
    assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", HashUtil.sha256Hex(new byte[0]));
    assertEquals(HashUtil.sha256Hex("abc".getBytes()), HashUtil.sha256Hex(new ByteArrayInputStream("abc".getBytes())));
    String h = HashUtil.bcryptHash("Secret@123");
    assertTrue(h.startsWith("$2a$12$"));
    assertTrue(HashUtil.bcryptVerify("Secret@123", h));
    assertFalse(HashUtil.bcryptVerify("wrong", h));
    assertFalse(HashUtil.bcryptVerify("x", "not-a-hash"));
  }
}
