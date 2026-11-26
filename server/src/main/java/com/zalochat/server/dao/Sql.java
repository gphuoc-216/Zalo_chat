package com.zalochat.server.dao;

/** Tiện ích dựng chuỗi placeholder cho IN (...) — chỉ sinh dấu '?', giá trị vẫn đi qua PreparedStatement. */
final class Sql {
  private Sql() {}

  /** @param n phải >= 1 */
  static String in(int n) {
    return "?" + ",?".repeat(n - 1);
  }
}
