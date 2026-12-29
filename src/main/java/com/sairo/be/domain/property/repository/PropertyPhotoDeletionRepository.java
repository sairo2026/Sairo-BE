package com.sairo.be.domain.property.repository;

import com.sairo.be.global.support.CleanupTimeLimit;
import java.time.Duration;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Repository
public class PropertyPhotoDeletionRepository {

  private static final String TARGET_TYPE = "PROPERTY_PHOTO";
  private static final long UNREGISTERED = 0;

  public record PendingPhoto(long photoId, String objectKey) {}

  private final JdbcClient jdbc;

  public PropertyPhotoDeletionRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void enqueueUnregistered(String objectKey) {
    CleanupTimeLimit.apply(jdbc);
    enqueue(new PendingPhoto(UNREGISTERED, objectKey));
  }

  public void enqueue(PendingPhoto pending) {
    jdbc.sql(
            """
            INSERT INTO deletion_pending_object (target_type, target_id, object_key)
            VALUES (:type, :photo, :key) ON CONFLICT DO NOTHING
            """)
        .param("type", TARGET_TYPE)
        .param("photo", pending.photoId())
        .param("key", pending.objectKey())
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public List<PendingPhoto> findDue(int limit) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            SELECT target_id, object_key FROM deletion_pending_object
            WHERE target_type = :type AND next_attempt_at <= now()
            ORDER BY next_attempt_at, target_id LIMIT :limit
            """)
        .param("type", TARGET_TYPE)
        .param("limit", limit)
        .query((rs, n) -> new PendingPhoto(rs.getLong("target_id"), rs.getString("object_key")))
        .list();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public boolean isUsed(String objectKey) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql("SELECT EXISTS (SELECT FROM property_photo WHERE object_key = :key)")
        .param("key", objectKey)
        .query(Boolean.class)
        .single();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void postpone(PendingPhoto pending, Duration delay) {
    CleanupTimeLimit.apply(jdbc);
    jdbc.sql(
            """
            UPDATE deletion_pending_object
            SET next_attempt_at = now() + :seconds * interval '1 second'
            WHERE target_type = :type AND target_id = :photo AND object_key = :key
            """)
        .param("seconds", delay.toSeconds())
        .param("type", TARGET_TYPE)
        .param("photo", pending.photoId())
        .param("key", pending.objectKey())
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void complete(PendingPhoto pending) {
    CleanupTimeLimit.apply(jdbc);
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
