package com.zalochat.shared.model;

/** Hồ sơ công khai của người dùng (không chứa email/mật khẩu) — dùng làm "sender" và danh sách thành viên. */
public record UserProfileDTO(long userId, String username, String displayName, String avatarUrl) {}
