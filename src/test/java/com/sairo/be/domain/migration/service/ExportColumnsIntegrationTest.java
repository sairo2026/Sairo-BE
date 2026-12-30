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

  // 보관·권한 확인용 내부 열은 CSV에 노출하지 않는다. 새 열은 항상 별도로 검토한다.
  private static Set<String> internalColumns(String table) {
    return switch (table) {
      case "property" -> Set.of("office_id", "version");
      case "property_category",
          "property_custom_field_definition",
          "property_owner_occupant",
          "customer_property_interest" ->
          Set.of("office_id");
      case "customer" -> Set.of("office_id", "version", "has_role_relation");
      case "customer_consultation" -> Set.of("version");
      case "customer_demand_condition" ->
          Set.of("office_id", "deleted_at", "deleted_by_membership_id");
      case "contract" -> Set.of("office_id", "duplicate_excluded_by_membership_id", "version");
      case "task" -> Set.of("office_id", "source_type", "source_id", "version");
      case "visit_coordination" -> Set.of("office_id", "reschedule_approval_id", "version");
      case "visit_candidate_property" -> Set.of("office_id", "property_office_id");
      case "visit_schedule_item" -> Set.of("office_id", "confirmed_request_id");
      default -> Set.of();
    };
  }

  private static List<List<Object>> exportedValues(
      ExportTables.Source source, List<List<Object>> raw) {
    var headers = raw.getFirst();
    var omitted = internalColumns(table(source));
    return raw.stream()
        .map(
            row ->
                java.util.stream.IntStream.range(0, headers.size())
                    .filter(i -> !omitted.contains(headers.get(i)))
                    .mapToObj(row::get)
                    .toList())
        .toList();
  }

  private static String starQuery(ExportTables.Source source) {
    return "SELECT t.* "
        + source
            .sql(false, false)
            .substring(source.sql(false, false).indexOf("FROM " + table(source)));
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
  void 내보내기는_허용한_열_전체를_표의_순서대로_명시한다() {
    List<ExportTables.Source> sources = wholeTableSources();
    assertThat(sources).hasSize(27);
    for (ExportTables.Source source : sources) {
      assertThat(source.sql(false, false)).doesNotContain("*");
      List<String> columns =
          jdbcTemplate.queryForList(
              "SELECT attname FROM pg_attribute WHERE attrelid = to_regclass(?) AND attnum > 0"
                  + " AND NOT attisdropped ORDER BY attnum",
              String.class,
              "public." + table(source));
      var omitted = internalColumns(table(source));
      assertThat(columns).as(source.fileName()).containsAll(omitted);
      var expected = columns.stream().filter(column -> !omitted.contains(column)).toList();
      assertThat(read(source.sql(false, false), 0).getFirst())
          .as(source.fileName())
          .isEqualTo(expected);
    }
  }

  @Test
  void 내보내는_값은_모든_열을_별표로_읽은_결과와_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long propertyId = createProperty(cookieOf(owner), "비교 매물", categoryIdOf("APARTMENT"));
    long customerId = insertCustomer(officeId, owner.membership().getId(), "비교 고객");
    jdbcTemplate.update(
        "UPDATE property SET building_name = '비교 건물', area_source = 'OFFICIAL',"
            + " area_source_date = DATE '2026-12-01', area_source_basis = '1|2|3|4|5' WHERE id = ?",
        propertyId);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type, ended_at, end_reason)"
            + " VALUES (?, 'SALE', now(), 'OTHER')",
        customerId);
    Map<String, Integer> expectedRows =
        Map.of("property", 1, "customer", 1, "customer_demand_condition", 1);
    for (ExportTables.Source source : wholeTableSources()) {
      List<List<Object>> rows = read(source.sql(false, false), officeId);
      assertThat(rows)
          .as(source.fileName())
          .isEqualTo(exportedValues(source, read(starQuery(source), officeId)));
      Integer expected = expectedRows.get(table(source));
      if (expected != null) {
        assertThat(rows).as(source.fileName()).hasSize(expected + 1);
      }
    }
  }

  private void readAcrossAddedColumn(String sql) {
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
                        stmt.execute("ALTER TABLE public.property ADD COLUMN export_probe bigint");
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
    ExportTables.Source source = ExportTables.PROPERTY.sources().getFirst();
    readAcrossAddedColumn(source.sql(false, false));
    assertThatThrownBy(() -> readAcrossAddedColumn(starQuery(source)))
        .hasStackTraceContaining("cached plan must not change result type");
  }
}
