package com.zalochat.shared.model;

/** Bảng message_receipts. State chỉ tiến một chiều SENT → DELIVERED → READ (ADR-004). */
public record Receipt(long messageId, long userId, State state, long updatedAt) {

  public enum State { SENT, DELIVERED, READ }
}
