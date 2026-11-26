package com.zalochat.shared.model;

/** Bảng conversations. p2pPairKey = "minUserId:maxUserId". */
public record Conversation(
    long conversationId,
    Type type,
    String name,
    String p2pPairKey,
    Long ownerId,
    String multicastAddr,
    long createdAt,
    long updatedAt) {

  public enum Type { P2P, GROUP }
}
