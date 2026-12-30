package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ExportColumnsIntegrationTest extends ExportIntegrationTestBase {

  private static final Set<String> SELECTED_COLUMNS = Set.of("property_photo", "contract_document");

  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;

  private static List<ExportTables.Source> wholeTableSources() {
    return Stream.concat(
            Arrays.stream(ExportTables.values()).flatMap(table -> table.sources().stream()),
            ExportGenerationService.ARCHIVE_SOURCES.stream())
        .filter(source -> !SELECTED_COLUMNS.contains(table(source)))
        .toList();
  }

  private static String table(ExportTables.Source source) {
    return source.fileName().replace(".csv", "");
  }

  private static String starQuery(ExportTables.Source source) {
    return "SELECT t.* " + source.sql().substring(source.sql().indexOf("FROM " + table(source)));
  }

  private List<List<Object>> read(String sql, long officeId) {
    return jdbcClient
        .sql(sql)
        .param("officeId", officeId)
        .query(
            (ResultSetExtractor<List<List<Object>>>)
                rs -> {
                  ResultSetMetaData meta = rs.getMetaData();
                  List<List<Object>> rows = new ArrayList<>();
                  List<Object> header = new ArrayList<>();
                  for (int i = 1; i <= meta.getColumnCount(); i++) {
                    header.add(meta.getColumnLabel(i));
                  }
                  rows.add(header);
                  while (rs.next()) {
                    List<Object> values = new ArrayList<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                      values.add(ExportGenerationService.cell(rs.getObject(i)));
                    }
                    rows.add(values);
                  }
                  return rows;
                });
  }

  @Test
  void 내보내기는_열_이름을_직접_적고_표의_모든_열을_같은_순서로_담는다() {
    List<ExportTables.Source> sources = wholeTableSources();
    assertThat(sources).hasSize(21);
    for (ExportTables.Source source : sources) {
      assertThat(source.sql()).doesNotContain("*");
      List<String> columns =
          jdbcTemplate.queryForList(
              "SELECT attname FROM pg_attribute WHERE attrelid = to_regclass(?) AND attnum > 0"
                  + " AND NOT attisdropped ORDER BY attnum",
              String.class,
              "public." + table(source));
      assertThat(read(source.sql(), 0).getFirst()).as(source.fileName()).isEqualTo(columns);
    }
  }

  @Test
  void 내보내는_값은_모든_열을_별표로_읽은_결과와_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    createProperty(cookieOf(owner), "비교 매물", categoryIdOf("APARTMENT"));
    long customerId = insertCustomer(officeId, owner.membership().getId(), "비교 고객");
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        customerId);
    Map<String, Integer> expectedRows =
        Map.of("property", 1, "customer", 1, "customer_demand_condition", 1);
    for (ExportTables.Source source : wholeTableSources()) {
      List<List<Object>> rows = read(source.sql(), officeId);
      assertThat(rows).as(source.fileName()).isEqualTo(read(starQuery(source), officeId));
      Integer expected = expectedRows.get(table(source));
      if (expected != null) {
        assertThat(rows).as(source.fileName()).hasSize(expected + 1);
      }
    }
  }

  private void readAcrossAddedColumn(String sql, String alterSql) {
    transactionTemplate.executeWithoutResult(
        status -> {
          status.setRollbackOnly();
          // 드라이버가 같은 SQL을 다시 준비할 수 있어 서버의 같은 실행 계획을 명시적으로 유지한다.
          jdbcTemplate.execute(
              (ConnectionCallback<Void>)
                  connection -> {
                    try (var stmt = connection.createStatement()) {
                      stmt.execute(
                          "PREPARE export_compat_probe (bigint) AS "
                              + sql.replace(":officeId", "$1"));
                      var before = connection.setSavepoint();
                      try {
                        for (int i = 0; i < 10; i++) {
                          try (var rs = stmt.executeQuery("EXECUTE export_compat_probe(0)")) {
                            assertThat(rs.getMetaData().getColumnCount()).isPositive();
                          }
                        }
                        stmt.execute(alterSql);
                        try (var rs = stmt.executeQuery("EXECUTE export_compat_probe(0)")) {
                          assertThat(rs.getMetaData().getColumnCount()).isPositive();
                        }
                      } catch (SQLException failure) {
                        connection.rollback(before);
                        throw failure;
                      } finally {
                        stmt.execute("DEALLOCATE export_compat_probe");
                      }
                    }
                    return null;
                  });
        });
  }

  @Test
  void 같은_접속에서_열이_늘어도_이름을_적은_조회는_이어지고_별표_조회는_실패한다() {
    Map<String, String> additions =
        Map.of(
            "property",
            "ALTER TABLE public.property ADD COLUMN building_name varchar(100), ADD COLUMN"
                + " area_source varchar(20)",
            "customer_demand_condition",
            "ALTER TABLE public.customer_demand_condition ADD COLUMN office_id bigint, ADD COLUMN"
                + " ended_at timestamptz");
    for (var entry : additions.entrySet()) {
      var source =
          wholeTableSources().stream()
              .filter(item -> entry.getKey().equals(table(item)))
              .findFirst()
              .orElseThrow();
      readAcrossAddedColumn(source.sql(), entry.getValue());
      assertThatThrownBy(() -> readAcrossAddedColumn(starQuery(source), entry.getValue()))
          .hasStackTraceContaining("cached plan must not change result type");
    }
  }
}
