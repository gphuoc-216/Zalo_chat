package com.zalochat.server;

import com.zalochat.shared.protocol.NdjsonReader;
import com.zalochat.shared.protocol.Packet;
import com.zalochat.shared.protocol.PacketType;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.UUID;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/** Client thô cho test tích hợp: TLS + NDJSON, đồng bộ. Gói đẩy (push) đến trong lúc chờ phản hồi được giữ lại trong backlog. */
final class TestClient implements AutoCloseable {
  final SSLSocket socket;
  long userId; // do test gán sau khi login
  private final NdjsonReader reader;
  private final OutputStream out;
  private final ArrayDeque<Packet> backlog = new ArrayDeque<>();

  TestClient(int port) throws Exception {
    socket = (SSLSocket) TestTls.clientContext().getSocketFactory().createSocket("localhost", port);
    SSLParameters p = socket.getSSLParameters();
    p.setEndpointIdentificationAlgorithm("HTTPS");
    socket.setSSLParameters(p);
    socket.setSoTimeout(10_000);
    socket.startHandshake();
    reader = new NdjsonReader(socket.getInputStream());
    out = socket.getOutputStream();
  }

  String send(PacketType type, Object payload) throws IOException {
    String id = UUID.randomUUID().toString();
    sendPacket(Packet.of(id, type, payload));
    return id;
  }

  /** Gửi nguyên gói đã dựng sẵn (vd. timestamp giả). */
  void sendPacket(Packet p) throws IOException {
    out.write((p.toJson() + "\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  /** Gói kế tiếp (backlog trước); null nếu server đã đóng kết nối hoặc quá 10s không có gì. */
  Packet read() {
    if (!backlog.isEmpty()) return backlog.poll();
    return readSocket();
  }

  private Packet readSocket() {
    try {
      String line = reader.readLine();
      return line == null ? null : Packet.parse(line);
    } catch (IOException e) {
      return null; // reset / đóng / timeout
    }
  }

  /** Gửi rồi đọc tới khi gặp phản hồi cùng requestId; các gói khác được giữ lại cho read()/awaitPush(). */
  Packet call(PacketType type, Object payload) throws IOException {
    String id = send(type, payload);
    for (Packet p; (p = readSocket()) != null; ) {
      if (id.equals(p.requestId())) return p;
      backlog.add(p);
    }
    throw new IOException("Connection closed before reply");
  }

  /** Chờ gói đẩy thuộc loại type (bỏ qua loại khác). null nếu hết thời gian. */
  Packet awaitPush(PacketType type) {
    for (Packet p; (p = read()) != null; ) {
      if (p.type() == type) return p;
    }
    return null;
  }

  /** Số gói loại type đang chờ trong backlog (sau khi đã gọi 1 call() để chắc chắn mọi gói trước đó đã đến). */
  long pending(PacketType type) {
    return backlog.stream().filter(p -> p.type() == type).count();
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
