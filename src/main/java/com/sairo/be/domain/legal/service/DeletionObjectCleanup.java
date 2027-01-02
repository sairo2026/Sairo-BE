package com.sairo.be.domain.legal.service;

import com.sairo.be.global.port.ObjectStorage;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Slf4j
@Profile("!migrate")
@Service
class DeletionObjectCleanup {

  private final JdbcClient jdbc;
  private final ObjectStorage storage;

  DeletionObjectCleanup(JdbcClient jdbc, ObjectStorage storage) {
    this.jdbc = jdbc;
    this.storage = storage;
  }

  void enqueue(String targetType, long targetId, String key) {
    if (key == null) {
      return;
    }
    jdbc.sql(
            """
            INSERT INTO deletion_pending_object (target_type, target_id, object_key)
            VALUES (:type, :target, :key) ON CONFLICT DO NOTHING
            """)
        .param("type", targetType)
        .param("target", targetId)
        .param("key", key)
        .update();
  }

  List<String> pending(String targetType, long targetId) {
    return jdbc.sql(
            """
            SELECT object_key FROM deletion_pending_object
            WHERE target_type = :type AND target_id = :target ORDER BY object_key
            """)
        .param("type", targetType)
        .param("target", targetId)
        .query(String.class)
        .list();
  }

  private boolean sharedCopy(String targetType, String key) {
    return RetentionGroupPurger.PROVIDER_CONTRACT_COPY.equals(targetType)
        && jdbc.sql("SELECT public.sairo_stored_file_in_use(:key)")
            .param("key", key)
            .query(Boolean.class)
            .single();
  }

  /** 업무 행과 삭제 목록의 커밋 뒤 호출한다. 실패한 항목은 다음 실행 대상으로 남긴다. */
  boolean deletePending(String targetType, long targetId) {
    boolean success = true;
    for (String key : pending(targetType, targetId)) {
      try {
        if (!sharedCopy(targetType, key)) {
          storage.delete(key);
        }
      } catch (RuntimeException e) {
        log.warn(
            "파기 대상 파일 삭제 실패 targetType={} targetId={} reason={}",
            targetType,
            targetId,
            e.getClass().getSimpleName());
        success = false;
        continue;
      }
      jdbc.sql(
              """
              DELETE FROM deletion_pending_object
              WHERE target_type = :type AND target_id = :target AND object_key = :key
              """)
          .param("type", targetType)
          .param("target", targetId)
          .param("key", key)
          .update();
    }
    return success;
  }
}
