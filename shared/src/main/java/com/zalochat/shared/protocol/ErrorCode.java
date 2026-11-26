package com.zalochat.shared.protocol;

/** Bảng mã lỗi toàn hệ thống — khớp docs/API-CONTRACTS.md §4. Tên enum chính là mã gửi qua payload.code. */
public enum ErrorCode {
  ERR_TLS_001("Chứng chỉ Server không hợp lệ / sai CN-SAN / hết hạn"),
  ERR_AUTH_001("Chưa đăng nhập"),
  ERR_AUTH_002("Tên đăng nhập hoặc mật khẩu không đúng"),
  ERR_AUTH_003("Tài khoản bị khóa tạm do đăng nhập sai nhiều lần"),
  ERR_AUTH_004("OTP sai, hết hạn hoặc nhập sai quá số lần cho phép"),
  ERR_AUTH_005("Trùng username hoặc email khi đăng ký"),
  ERR_MAIL_001("Gửi email OTP thất bại"),
  ERR_CHAT_001("Không phải thành viên hội thoại hoặc thiếu quyền"),
  ERR_CHAT_002("Dữ liệu gói tin không hợp lệ"),
  ERR_CHAT_003("Người nhận, phòng chat hoặc tin nhắn không tồn tại"),
  ERR_MEDIA_001("Quá dung lượng, sai định dạng hoặc ảnh quá lớn"),
  ERR_MEDIA_002("Sai checksum SHA-256"),
  ERR_MEDIA_003("transferToken hết hạn hoặc sai chữ ký"),
  ERR_MEDIA_004("Không tìm thấy tệp hoặc thiết bị ghi âm"),
  ERR_SYS_500("Lỗi hệ thống");

  private final String defaultMessage;

  ErrorCode(String defaultMessage) {
    this.defaultMessage = defaultMessage;
  }

  public String defaultMessage() {
    return defaultMessage;
  }
}
