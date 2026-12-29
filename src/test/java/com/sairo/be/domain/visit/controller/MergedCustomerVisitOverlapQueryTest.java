package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

@IntegrationTest
class MergedCustomerVisitOverlapQueryTest extends VisitOutcomeTestBase {

  private static final Path QUERY =
      Path.of("src/test/resources/db/checks/merged-customer-visit-overlap.sql");
  private static final String FROM = "2026-12-01T02:00:00+09:00";
  private static final String TO = "2026-12-01T02:30:00+09:00";
  private static final String DURING = "2026-12-01T02:10:00+09:00";

  private void requireCounts(long merges, long visits) throws Exception {
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            Files.readString(QUERY)
                .replace(":'from_at'", "'" + FROM + "'")
                .replace(":'to_at'", "'" + TO + "'"));
    assertThat(row).hasSize(2);
    assertThat(row.get("merge_count")).isEqualTo(merges);
    assertThat(row.get("overlapping_visit_count")).isEqualTo(visits);
  }

  private long customer(RequestFixture f, String name) {
    return insertCustomer(f.owner().office().getId(), f.owner().membership().getId(), name);
  }

  private long visit(RequestFixture f, long customer, String from, String to, String travelEnd)
      throws Exception {
    long coordination =
        createCoordination(
                f.cookie(), customer, null, today(), today().plusDays(10), newProperty(f.cookie()))
            .get("coordinationId")
            .longValue();
    Long candidate =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?",
            Long.class,
            coordination);
    return insertBusyItem(
        coordination, candidate, f.owner().office().getId(), visitDay(), from, to, travelEnd);
  }

  private void merge(RequestFixture f, long primary, long merged, String at) {
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id, executed_at) VALUES (?, ?, ?, ?::timestamptz)",
        primary,
        merged,
        f.owner().membership().getId(),
        at);
  }

  @Test
  void 병합된_고객의_겹치는_방문만_센다() throws Exception {
    RequestFixture f = requestFixture();
    long primary = customer(f, "이대표");
    long merged = customer(f, "이중복");
    long other = customer(f, "김무관");
    visit(f, primary, "10:00", "11:00", null);
    visit(f, other, "10:00", "11:00", null);
    long later = visit(f, merged, "11:00", "12:00", null);
    requireCounts(0, 0);

    merge(f, primary, merged, DURING);
    requireCounts(1, 0);

    long overlapping = visit(f, merged, "10:30", "10:50", null);
    requireCounts(1, 2);

    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET result = 'CANCELLED' WHERE id = ?", overlapping);
    requireCounts(1, 0);

    visit(f, primary, "09:00", "09:30", "10:10");
    requireCounts(1, 2);
    assertThat(later).isPositive();
  }

  @Test
  void 여러_번_합친_고객은_마지막_대표까지_모아_보고_시간_밖의_병합은_세지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long first = customer(f, "박하나");
    long second = customer(f, "박둘");
    long third = customer(f, "박셋");
    visit(f, first, "10:00", "11:00", null);
    visit(f, third, "10:30", "11:30", null);

    merge(f, second, first, DURING);
    requireCounts(1, 0);
    merge(f, third, second, TO);
    requireCounts(1, 2);

    jdbcTemplate.update(
        "UPDATE customer_merge_log SET executed_at = ?::timestamptz WHERE merged_customer_id = ?",
        TO,
        first);
    requireCounts(0, 0);
  }
}
