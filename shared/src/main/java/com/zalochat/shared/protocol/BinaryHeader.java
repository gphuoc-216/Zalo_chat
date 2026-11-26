package com.zalochat.shared.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.zalochat.shared.util.JsonUtil;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Header khung nhị phân Port 5001 (docs/API-CONTRACTS.md §2.1):
 * Magic(4B "ZLCH") | OpCode(1B) | HeaderLen(4B big-endian, &lt;= 8192) | HeaderJSON(UTF-8).
 * Dữ liệu thô (fileSize bytes) đi ngay sau header và do lớp truyền tải stream theo chunk 64 KB.
 */
public record BinaryHeader(OpCode opCode, JsonNode json) {

  public static final int MAGIC = 0x5A4C4348; // "ZLCH"
  public static final int MAX_HEADER_LEN = 8192;
  public static final int CHUNK_SIZE = 65_536;

  public enum OpCode {
    UPLOAD(0x01), DOWNLOAD(0x02), DOWNLOAD_THUMB(0x03),
    /** Người trình chiếu đẩy khung hình JPEG: sau header là chuỗi [int32 độ dài | JPEG], độ dài 0 = kết thúc. */
    SCREEN_FRAME_PUSH(0x04),
    /** Người xem nhận khung hình: server trả 1 dòng JSON {"status":"OK"} rồi chuỗi [int32 độ dài | JPEG]; độ dài 0 = kết thúc. */
    SCREEN_FRAME_SUBSCRIBE(0x05);

    public final int code;

    OpCode(int code) {
      this.code = code;
    }

    static OpCode of(int code) throws IOException {
      for (OpCode o : values()) {
        if (o.code == code) return o;
      }
      throw new IOException("Unknown OpCode: " + code);
    }
  }

  public void writeTo(OutputStream out) throws IOException {
    byte[] body = JsonUtil.toJson(json).getBytes(StandardCharsets.UTF_8);
    if (body.length > MAX_HEADER_LEN) {
      throw new IOException("Header exceeds " + MAX_HEADER_LEN + " bytes");
    }
    DataOutputStream d = new DataOutputStream(out);
    d.writeInt(MAGIC);
    d.writeByte(opCode.code);
    d.writeInt(body.length);
    d.write(body);
    d.flush();
  }

  /** @throws IOException sai magic, OpCode lạ, độ dài header sai hoặc stream đứt giữa chừng. */
  public static BinaryHeader readFrom(InputStream in) throws IOException {
    DataInputStream d = new DataInputStream(in);
    if (d.readInt() != MAGIC) throw new IOException("Bad magic");
    OpCode op = OpCode.of(d.readUnsignedByte());
    int len = d.readInt();
    if (len < 0 || len > MAX_HEADER_LEN) throw new IOException("Bad header length: " + len);
    byte[] body = new byte[len];
    d.readFully(body);
    try {
      return new BinaryHeader(op, JsonUtil.MAPPER.readTree(new String(body, StandardCharsets.UTF_8)));
    } catch (IOException e) {
      throw new IOException("Invalid header JSON", e);
    }
  }
}
