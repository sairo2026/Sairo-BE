package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportNotCancelledItem;
import com.sairo.be.domain.migration.entity.ImportSheetInfo;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Repository
public class ImportBatchJdbcRepository {

  public static final String RESUMABLE =
      "COALESCE(b.run_generation = b.updated_at AND b.run_membership_id IS NOT NULL"
          + " AND b.run_attempts < :attempts"
          + " AND b.run_heartbeat_at >= now() - make_interval(secs => :deadline), false)";

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final String CURRENT_MAPPING =
      "b.id = :id AND b.office_id = :officeId AND b.version = :version AND"
          + " b.file_deleted_at IS NULL AND :mappingId ="
          + " (SELECT v.id FROM import_mapping_version v WHERE v.import_batch_id = b.id"
          + " ORDER BY v.version_no DESC LIMIT 1)";

  private final JdbcClient jdbcClient;

  public ImportBatchJdbcRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Set<Long> lockCancellationTargets(long officeId, ImportTargetType type, List<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    String sql =
        switch (type) {
          case CUSTOMER ->
              "SELECT id FROM customer WHERE office_id = :officeId AND id IN (:ids)"
                  + " ORDER BY id FOR UPDATE";
          case PROPERTY ->
              "SELECT id FROM property WHERE office_id = :officeId AND id IN (:ids)"
                  + " ORDER BY id FOR UPDATE";
          case CONTRACT ->
              "SELECT id FROM contract WHERE office_id = :officeId AND id IN (:ids)"
                  + " ORDER BY id FOR UPDATE";
        };
    return Set.copyOf(
        jdbcClient.sql(sql).param("officeId", officeId).param("ids", ids).query(Long.class).list());
  }

  public void saveSheets(long batchId, List<ImportSheetInfo> sheets) {
    ArrayNode array = MAPPER.createArrayNode();
    for (ImportSheetInfo sheet : sheets) {
      ObjectNode node = array.addObject();
      node.put("name", sheet.name());
      node.put("row_count", sheet.rowCount());
      node.put("column_count", sheet.columnCount());
      node.put("header_hash", sheet.headerHash());
    }
    jdbcClient
        .sql("UPDATE import_batch SET sheets = CAST(:sheets AS jsonb) WHERE id = :id")
        .param("sheets", array.toString())
        .param("id", batchId)
        .update();
  }

  public List<ImportSheetInfo> findSheets(long batchId) {
    String json =
        jdbcClient
            .sql("SELECT sheets::text FROM import_batch WHERE id = :id")
            .param("id", batchId)
            .query(String.class)
            .optional()
            .orElse(null);
    List<ImportSheetInfo> sheets = new ArrayList<>();
    if (json == null) {
      return sheets;
    }
    for (JsonNode node : MAPPER.readTree(json)) {
      sheets.add(
          new ImportSheetInfo(
              node.get("name").asString(),
              node.get("row_count").asInt(),
              node.get("column_count").asInt(),
              node.path("header_hash").asString(null)));
    }
    return sheets;
  }

  public boolean markPreviewed(
      long officeId, long batchId, long version, long mappingId, boolean markMapping) {
    var params =
        Map.of("id", batchId, "officeId", officeId, "version", version, "mappingId", mappingId);
    if (markMapping
        && jdbcClient
                .sql(
                    "UPDATE import_batch b SET status = 'PREVIEW', updated_at = now() WHERE"
                        + " b.status = 'MAPPING' AND "
                        + CURRENT_MAPPING)
                .params(params)
                .update()
            == 1) {
      return true;
    }
    // 같은 미리보기를 먼저 완료한 요청이 상태를 바꿨을 수 있다.
    return jdbcClient
            .sql(
                "UPDATE import_batch b SET updated_at = now() WHERE b.status = 'PREVIEW' AND "
                    + CURRENT_MAPPING)
            .params(params)
            .update()
        == 1;
  }

  public void markCancelled(
      long batchId, Instant cancelledAt, int cancelledCount, List<ImportNotCancelledItem> items) {
    ArrayNode array = MAPPER.createArrayNode();
    for (ImportNotCancelledItem item : items) {
      ObjectNode node = array.addObject();
      node.put("entityType", item.entityType());
      node.put("entityId", item.entityId());
      node.put("reason", item.reason());
    }
    jdbcClient
        .sql(
            "UPDATE import_batch SET status = 'CANCELLED', cancelled_at = :at, cancelled_count ="
                + " :count, not_cancelled_items = CAST(:items AS jsonb), cancellable_until = NULL,"
                + " updated_at = :at, version = version + 1 WHERE id = :id")
        .param("at", Timestamp.from(cancelledAt))
        .param("count", cancelledCount)
        .param("items", array.toString())
        .param("id", batchId)
        .update();
  }

  public List<ImportNotCancelledItem> findNotCancelled(long batchId) {
    String json =
        jdbcClient
            .sql("SELECT not_cancelled_items::text FROM import_batch WHERE id = :id")
            .param("id", batchId)
            .query(String.class)
            .optional()
            .orElse(null);
    List<ImportNotCancelledItem> items = new ArrayList<>();
    if (json == null) {
      return items;
    }
    for (JsonNode node : MAPPER.readTree(json)) {
      items.add(
          new ImportNotCancelledItem(
              node.get("entityType").asString(),
              node.get("entityId").asLong(),
              node.get("reason").asString()));
    }
    return items;
  }

  // 실행 중은 월 경계를 넘어도 자리를 예약한다. 종료 후에는 해당 월에 실제 저장 또는 취소한
  // 묶음만 센다. 재시도는 같은 묶음의 사용량을 대체한다. 지원 요청은 기존과 같이 별도다.
  public int countMonthlyUsage(
      long officeId, long sameBatch, Instant start, Instant end, int limit) {
    return jdbcClient
        .sql(
            """
            SELECT count(*) FROM (
              SELECT 1 FROM import_batch b
               WHERE b.office_id = :officeId AND b.id <> :sameBatch
                 AND (b.status = 'EXECUTING' OR (
                      coalesce(b.executed_at,b.updated_at) >= :start
                      AND coalesce(b.executed_at,b.updated_at) < :end
                      AND (b.cancelled_count >= 1 OR EXISTS (
                        SELECT 1 FROM import_record_link l WHERE l.batch_id = b.id))))
                 AND NOT EXISTS (
                   SELECT 1 FROM import_support_request r
                    WHERE r.import_batch_id = b.id AND r.status NOT IN ('CANCELLED','REJECTED'))
               LIMIT :limit
            ) counted
            """)
        .param("officeId", officeId)
        .param("sameBatch", sameBatch)
        .param("start", Timestamp.from(start))
        .param("end", Timestamp.from(end))
        .param("limit", limit)
        .query(Integer.class)
        .single();
  }

  public int countExecuting(long officeId) {
    Integer running =
        jdbcClient
            .sql(
                "SELECT count(*) FROM import_batch b WHERE b.office_id = :officeId AND b.status ="
                    + " 'EXECUTING' AND NOT EXISTS (SELECT 1 FROM import_support_request r WHERE"
                    + " r.import_batch_id = b.id AND r.status NOT IN ('CANCELLED','REJECTED'))")
            .param("officeId", officeId)
            .query(Integer.class)
            .single();
    return running == null ? 0 : running;
  }

  public record RowCounts(long succeeded, long failed, long skipped) {}

  public Map<Long, RowCounts> countRows(List<Long> batchIds) {
    if (batchIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, RowCounts> counts = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT batch_id, count(*) FILTER (WHERE result = 'SUCCEEDED'),"
                + " count(*) FILTER (WHERE result = 'FAILED'),"
                + " count(*) FILTER (WHERE result = 'SKIPPED')"
                + " FROM import_row_result WHERE batch_id IN (:ids) GROUP BY batch_id")
        .param("ids", batchIds)
        .query(
            (rs, rowNum) ->
                counts.put(
                    rs.getLong(1), new RowCounts(rs.getLong(2), rs.getLong(3), rs.getLong(4))))
        .list();
    return counts;
  }

  public void beat(long batchId, Instant generation, Instant now) {
    jdbcClient
        .sql(
            "UPDATE import_batch SET run_heartbeat_at = :now WHERE id = :id"
                + " AND status = 'EXECUTING' AND updated_at = :generation")
        .param("now", Timestamp.from(now))
        .param("id", batchId)
        .param("generation", Timestamp.from(generation))
        .update();
  }

  public void markGeneration(long batchId, Instant generation) {
    jdbcClient
        .sql(
            "UPDATE import_batch SET run_generation = updated_at WHERE id = :id"
                + " AND status = 'EXECUTING' AND updated_at = :generation")
        .param("id", batchId)
        .param("generation", Timestamp.from(generation))
        .update();
  }

  public boolean ownsRunInfo(long batchId) {
    return jdbcClient
        .sql("SELECT COALESCE(run_generation = updated_at, false) FROM import_batch WHERE id = :id")
        .param("id", batchId)
        .query(Boolean.class)
        .single();
  }

  public boolean isResumable(long batchId, Duration deadline, int maxAttempts) {
    return jdbcClient
        .sql("SELECT " + RESUMABLE + " FROM import_batch b WHERE b.id = :id")
        .param("attempts", maxAttempts)
        .param("deadline", deadline.toSeconds())
        .param("id", batchId)
        .query(Boolean.class)
        .single();
  }

  public List<Long> findLostRuns(Duration lost, int limit) {
    return jdbcClient
        .sql(
            "SELECT id FROM import_batch WHERE status = 'EXECUTING'"
                + " AND run_generation = updated_at"
                + " AND run_heartbeat_at < now() - make_interval(secs => :seconds)"
                + " ORDER BY id LIMIT :limit")
        .param("seconds", lost.toSeconds())
        .param("limit", limit)
        .query(Long.class)
        .list();
  }
}
