package com.sairo.be.domain.migration.repository;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Repository
public class ImportRowCorrectionJdbcRepository {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private final JdbcClient jdbcClient;

  public ImportRowCorrectionJdbcRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Map<Integer, Map<String, String>> findByBatch(long batchId) {
    Map<Integer, Map<String, String>> result = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT source_row_number, corrected_values::text FROM import_row_result"
                + " WHERE batch_id = :batchId AND corrected_values IS NOT NULL")
        .param("batchId", batchId)
        .query(
            (rs, index) -> {
              result.put(rs.getInt(1), parse(rs.getString(2)));
              return 0;
            })
        .list();
    return result;
  }

  public Map<String, String> find(long batchId, int rowNumber) {
    return findByBatch(batchId).getOrDefault(rowNumber, Map.of());
  }

  public void saveAll(long batchId, Map<Integer, Map<String, String>> valuesByRow) {
    if (valuesByRow.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            "UPDATE import_row_result r SET corrected_values = v.body, updated_at = now()"
                + " FROM (SELECT unnest(:rows) AS row_no, unnest(:bodies)::jsonb AS body) v"
                + " WHERE r.batch_id = :batchId AND r.source_row_number = v.row_no"
                + " AND r.result = 'FAILED'")
        .param("rows", valuesByRow.keySet().toArray(Integer[]::new))
        .param(
            "bodies",
            valuesByRow.values().stream()
                .map(values -> json(values).toString())
                .toArray(String[]::new))
        .param("batchId", batchId)
        .update();
    raiseVersion(batchId);
  }

  private void raiseVersion(long batchId) {
    jdbcClient
        .sql(
            "UPDATE import_batch SET correction_base_version = CASE WHEN corrected_version ="
                + " version THEN correction_base_version ELSE version END,"
                + " corrected_version = version + 1, version = version + 1 WHERE id = :id")
        .param("id", batchId)
        .update();
  }

  private static ObjectNode json(Map<String, String> values) {
    ObjectNode node = MAPPER.createObjectNode();
    values.forEach(node::put);
    return node;
  }

  public void save(long batchId, int rowNumber, Map<String, String> values) {
    ObjectNode node = json(values);
    jdbcClient
        .sql(
            "UPDATE import_row_result SET corrected_values = CAST(:values AS jsonb),"
                + " updated_at = now() WHERE batch_id = :batchId AND source_row_number = :row")
        .param("values", node.toString())
        .param("batchId", batchId)
        .param("row", rowNumber)
        .update();
    raiseVersion(batchId);
  }

  private static Map<String, String> parse(String json) {
    Map<String, String> values = new LinkedHashMap<>();
    JsonNode node = MAPPER.readTree(json);
    for (String name : node.propertyNames()) {
      values.put(name, node.get(name).asString());
    }
    return values;
  }
}
