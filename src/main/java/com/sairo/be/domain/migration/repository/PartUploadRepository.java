package com.sairo.be.domain.migration.repository;

import com.sairo.be.global.port.PartUploads.Kind;
import com.sairo.be.global.port.PartUploads.Target;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PartUploadRepository {

  public record DocumentUpload(
      long id,
      String fileName,
      long size,
      String sha256,
      int partBytes,
      int partCount,
      String status,
      Instant updatedAt) {

    public boolean uploading() {
      return "UPLOADING".equals(status);
    }

    public int sizeOf(int partNo) {
      return partNo < partCount - 1 ? partBytes : (int) (size - (long) partBytes * (partCount - 1));
    }
  }

  private static final String SELECT =
      "SELECT id, file_name, file_size, file_sha256, part_bytes, part_count, status, updated_at"
          + " FROM import_upload WHERE kind = :kind AND subject_id = :subject AND user_id = :user"
          + " AND office_id IS NOT DISTINCT FROM CAST(:office AS bigint)";

  private final JdbcClient jdbc;

  public PartUploadRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  private JdbcClient.StatementSpec with(Target target, String sql) {
    return jdbc.sql(sql)
        .param("kind", target.kind().name())
        .param("subject", target.subjectId())
        .param("user", target.userId())
        .param("office", target.officeId());
  }

  public long insert(
      Target target,
      String fileName,
      long size,
      String sha256,
      int partBytes,
      int partCount,
      Instant now) {
    return with(
            target,
            """
            INSERT INTO import_upload (kind, subject_id, user_id, office_id, membership_id,
                file_name, file_size, file_sha256, part_bytes, part_count, created_at, updated_at)
            VALUES (:kind, :subject, :user, :office, :member, :name, :size, :sha, :partBytes,
                :parts, :now, :now)
            RETURNING id
            """)
        .param("member", target.membershipId())
        .param("name", fileName)
        .param("size", size)
        .param("sha", sha256)
        .param("partBytes", partBytes)
        .param("parts", partCount)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public long insertOperatorAttachment(
      Target target,
      String fileName,
      long size,
      String sha256,
      int partBytes,
      int partCount,
      Instant now) {
    return jdbc.sql(
            """
            SELECT public.sairo_start_operator_attachment_upload(
                :subject, :user, :name, :size, :sha, :partBytes, :parts, :now)
            """)
        .param("subject", target.subjectId())
        .param("user", target.userId())
        .param("name", fileName)
        .param("size", size)
        .param("sha", sha256)
        .param("partBytes", partBytes)
        .param("parts", partCount)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Optional<DocumentUpload> find(Target target, long id, boolean lock) {
    return with(target, SELECT + " AND id = :id" + (lock ? " FOR UPDATE" : ""))
        .param("id", id)
        .query(PartUploadRepository::map)
        .optional();
  }

  public Optional<DocumentUpload> findResumable(
      Target target, long size, String sha256, Instant aliveSince) {
    return with(
            target,
            SELECT
                + " AND status = 'UPLOADING' AND file_size = :size AND file_sha256 = :sha"
                + " AND updated_at >= :alive ORDER BY id DESC LIMIT 1")
        .param("size", size)
        .param("sha", sha256)
        .param("alive", Timestamp.from(aliveSince))
        .query(PartUploadRepository::map)
        .optional();
  }

  public int countOpen(Set<Kind> kinds, long userId, Instant aliveSince) {
    return jdbc.sql(
            "SELECT count(*) FROM import_upload WHERE user_id = :user AND kind <> 'IMPORT'"
                + " AND kind IN (:kinds) AND status = 'UPLOADING' AND updated_at >= :alive")
        .param("kinds", kinds.stream().map(Kind::name).toList())
        .param("user", userId)
        .param("alive", Timestamp.from(aliveSince))
        .query(Integer.class)
        .single();
  }

  public void cancel(long id, Instant now) {
    jdbc.sql("UPDATE import_upload SET status = 'CANCELLED', updated_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void complete(long id, Instant now) {
    jdbc.sql("UPDATE import_upload SET status = 'COMPLETED', updated_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  private static DocumentUpload map(ResultSet rs, int rowNum) throws SQLException {
    return new DocumentUpload(
        rs.getLong("id"),
        rs.getString("file_name"),
        rs.getLong("file_size"),
        rs.getString("file_sha256"),
        rs.getInt("part_bytes"),
        rs.getInt("part_count"),
        rs.getString("status"),
        rs.getTimestamp("updated_at").toInstant());
  }
}
