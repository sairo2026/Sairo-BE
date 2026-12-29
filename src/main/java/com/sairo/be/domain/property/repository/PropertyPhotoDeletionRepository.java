package com.sairo.be.domain.property.repository;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyPhotoDeletionRepository {

  private static final String TARGET_TYPE = "PROPERTY_PHOTO";

  public record PendingPhoto(long photoId, String objectKey) {}

  private final JdbcClient jdbc;

  public PropertyPhotoDeletionRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void enqueue(long photoId, String objectKey) {
    jdbc.sql(
            """
            INSERT INTO deletion_pending_object (target_type, target_id, object_key)
            VALUES (:type, :photo, :key) ON CONFLICT DO NOTHING
            """)
        .param("type", TARGET_TYPE)
        .param("photo", photoId)
        .param("key", objectKey)
        .update();
  }

  public List<PendingPhoto> findPending(long afterPhotoId, int limit) {
    return jdbc.sql(
            """
            SELECT target_id, object_key FROM deletion_pending_object
            WHERE target_type = :type AND target_id > :after
            ORDER BY target_id LIMIT :limit
            """)
        .param("type", TARGET_TYPE)
        .param("after", afterPhotoId)
        .param("limit", limit)
        .query((rs, n) -> new PendingPhoto(rs.getLong("target_id"), rs.getString("object_key")))
        .list();
  }

  public void complete(PendingPhoto pending) {
    jdbc.sql(
            """
            DELETE FROM deletion_pending_object
            WHERE target_type = :type AND target_id = :photo AND object_key = :key
            """)
        .param("type", TARGET_TYPE)
        .param("photo", pending.photoId())
        .param("key", pending.objectKey())
        .update();
  }
}
