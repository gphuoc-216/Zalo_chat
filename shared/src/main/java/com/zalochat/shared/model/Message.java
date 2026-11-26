package com.zalochat.shared.model;

/** Bảng messages. serverTimeMs do server sinh (UTC epoch ms). */
public record Message(
    long messageId,
    String clientMsgId,
    long conversationId,
    long senderId,
    Type msgType,
    String content,
    long serverTimeMs,
    boolean deleted) {

  public enum Type { TEXT, IMAGE, VIDEO, SOUND, FILE, SYSTEM }
}
