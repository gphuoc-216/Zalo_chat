package com.zalochat.shared.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** Bảng users. passwordHash không bao giờ được serialize ra JSON. */
public record User(
    long userId,
    String username,
    String email,
    @JsonIgnore String passwordHash,
    String displayName,
    String avatarUrl,
    Status status,
    Long lastSeenAt,
    boolean verified,
    long createdAt) {

  public enum Status { ONLINE, OFFLINE, BUSY }
}
