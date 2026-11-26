package com.zalochat.server.dao;

import com.zalochat.shared.model.Attachment;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** message_attachments. Đường dẫn lưu là tương đối so với STORAGE_DIR và chỉ chứa UUID/ngày (không bao giờ chứa tên tệp của client). */
public final class AttachmentDAO {

  /** Bản ghi + cờ allowed: user có quyền đọc không (thành viên hội thoại chứa tin gắn tệp, hoặc là người tải lên khi chưa gắn tin). */
  public record Access(Attachment attachment, boolean allowed) {}

  private static final String COLS =
      "a.attachment_id, a.message_id, a.uploader_id, a.original_name, a.mime_type, a.file_size_bytes, a.sha256_checksum, "
          + "a.storage_path, a.thumbnail_path, a.duration_ms, a.width, a.height, a.created_at";

  public void insert(Connection c, Attachment a) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO message_attachments (attachment_id, message_id, uploader_id, original_name, mime_type, file_size_bytes, "
                + "sha256_checksum, storage_path, thumbnail_path, duration_ms, width, height, created_at) "
                + "VALUES (?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      ps.setString(1, a.attachmentId());
      ps.setLong(2, a.uploaderId());
      ps.setString(3, a.originalName());
      ps.setString(4, a.mimeType());
      ps.setLong(5, a.fileSizeBytes());
      ps.setString(6, a.sha256Checksum());
      ps.setString(7, a.storagePath());
      ps.setString(8, a.thumbnailPath());
      setInt(ps, 9, a.durationMs());
      setInt(ps, 10, a.width());
      setInt(ps, 11, a.height());
      ps.setLong(12, a.createdAt());
      ps.executeUpdate();
    }
  }

  public Optional<Attachment> findById(Connection c, String attachmentId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("SELECT " + COLS + " FROM message_attachments a WHERE a.attachment_id = ?")) {
      ps.setString(1, attachmentId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(map(rs)) : Optional.empty();
      }
    }
  }

  /** Chống IDOR: kèm cờ quyền đọc của userId (thành viên hội thoại của tin chứa tệp). */
  public Optional<Access> findForUser(Connection c, String attachmentId, long userId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement(
            "SELECT " + COLS + ", ((a.message_id IS NULL AND a.uploader_id = ?) OR EXISTS ("
                + "SELECT 1 FROM messages m JOIN conversation_members cm ON cm.conversation_id = m.conversation_id AND cm.user_id = ? "
                + "WHERE m.message_id = a.message_id)) AS allowed "
                + "FROM message_attachments a WHERE a.attachment_id = ?")) {
      ps.setLong(1, userId);
      ps.setLong(2, userId);
      ps.setString(3, attachmentId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(new Access(map(rs), rs.getBoolean("allowed"))) : Optional.empty();
      }
    }
  }

  /** Tệp do chính uploaderId tải lên và chưa gắn vào tin nào (khóa dòng để 2 tin không dùng chung 1 tệp). */
  public Optional<Attachment> findUnlinkedOwned(Connection c, String attachmentId, long uploaderId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT " + COLS + " FROM message_attachments a WHERE a.attachment_id = ? AND a.uploader_id = ? AND a.message_id IS NULL FOR UPDATE")) {
      ps.setString(1, attachmentId);
      ps.setLong(2, uploaderId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(map(rs)) : Optional.empty();
      }
    }
  }

  /** @return true nếu gắn thành công (tệp thuộc uploaderId và chưa gắn tin nào). */
  public boolean linkToMessage(Connection c, String attachmentId, long messageId, long uploaderId) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("UPDATE message_attachments SET message_id = ? WHERE attachment_id = ? AND uploader_id = ? AND message_id IS NULL")) {
      ps.setLong(1, messageId);
      ps.setString(2, attachmentId);
      ps.setLong(3, uploaderId);
      return ps.executeUpdate() > 0;
    }
  }

  /** Bản ghi mồ côi (message_id IS NULL) tạo trước mốc olderThanMs. */
  public List<Attachment> findOrphans(Connection c, long olderThanMs, int limit) throws SQLException {
    try (PreparedStatement ps =
        c.prepareStatement("SELECT " + COLS + " FROM message_attachments a WHERE a.message_id IS NULL AND a.created_at < ? ORDER BY a.created_at LIMIT ?")) {
      ps.setLong(1, olderThanMs);
      ps.setInt(2, limit);
      try (ResultSet rs = ps.executeQuery()) {
        List<Attachment> out = new ArrayList<>();
        while (rs.next()) out.add(map(rs));
        return out;
      }
    }
  }

  /** Chỉ xóa nếu vẫn còn mồ côi (tránh xóa nhầm tệp vừa được gắn vào tin). */
  public boolean deleteOrphan(Connection c, String attachmentId) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement("DELETE FROM message_attachments WHERE attachment_id = ? AND message_id IS NULL")) {
      ps.setString(1, attachmentId);
      return ps.executeUpdate() > 0;
    }
  }

  private static Attachment map(ResultSet rs) throws SQLException {
    Long msg = (Long) rs.getObject("message_id");
    return new Attachment(
        rs.getString("attachment_id"), msg, rs.getLong("uploader_id"), rs.getString("original_name"), rs.getString("mime_type"),
        rs.getLong("file_size_bytes"), rs.getString("sha256_checksum"), rs.getString("storage_path"), rs.getString("thumbnail_path"),
        (Integer) rs.getObject("duration_ms"), (Integer) rs.getObject("width"), (Integer) rs.getObject("height"), rs.getLong("created_at"));
  }

  private static void setInt(PreparedStatement ps, int idx, Integer v) throws SQLException {
    if (v == null) ps.setNull(idx, Types.INTEGER);
    else ps.setInt(idx, v);
  }
}
