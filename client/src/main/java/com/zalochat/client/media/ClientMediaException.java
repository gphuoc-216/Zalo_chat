package com.zalochat.client.media;

import java.io.IOException;

/** Lỗi media phía client; code là ErrorCode của hợp đồng (ERR_MEDIA_001..004, ERR_CHAT_001...) hoặc "CANCELLED" khi người dùng hủy. */
public final class ClientMediaException extends IOException {
  public static final String CANCELLED = "CANCELLED";

  public final String code;

  public ClientMediaException(String code, String message) {
    super(message);
    this.code = code;
  }
}
