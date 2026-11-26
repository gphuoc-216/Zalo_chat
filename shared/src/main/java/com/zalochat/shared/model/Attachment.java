package com.zalochat.shared.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** Bảng message_attachments. storagePath là đường dẫn nội bộ server, không serialize ra JSON. */
public record Attachment(
    String attachmentId,
    Long messageId,
    long uploaderId,
    String originalName,
    String mimeType,
    long fileSizeBytes,
    String sha256Checksum,
    @JsonIgnore String storagePath,
    String thumbnailPath,
    Integer durationMs,
    Integer width,
    Integer height,
    long createdAt) {}
