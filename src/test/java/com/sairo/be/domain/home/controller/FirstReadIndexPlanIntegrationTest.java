package com.sairo.be.domain.home.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class FirstReadIndexPlanIntegrationTest extends VisitIntegrationTestBase {

  @Autowired private PlatformTransactionManager transactions;

  @Test
  void 배포_검증_파일은_이행으로_만든_색인을_통과시킨다() throws Exception {
    String verify =
        Files.readString(Path.of("deploy/db-runtime/verify-v169.sql"))
            .replaceFirst("(?m)^SET search_path.*$", "");

    assertThat(jdbcTemplate.queryForObject(verify.replaceAll(";\\s*$", ""), Boolean.class))
        .isTrue();
  }

  @Test
  void 방문_건수와_매물_목록_조회는_새_색인만_읽는다() {
    assertPlan(
        "ix_visit_schedule_item_office_start_active",
        "SELECT (si.scheduled_start_at AT TIME ZONE 'Asia/Seoul')::date AS day, count(*)"
            + " FROM visit_schedule_item si WHERE si.office_id = 1 AND si.result <> 'CANCELLED'"
            + " AND si.scheduled_start_at >= now() AND si.scheduled_start_at < now()"
            + " GROUP BY day");
    assertPlan(
        "ix_property_owner_occupant_current_cover",
        "SELECT oo.id, oo.property_id, oo.office_id, oo.customer_id FROM property_owner_occupant oo"
            + " WHERE oo.property_id IN (1, 2) AND oo.role = 'OWNER'"
            + " AND oo.start_date <= current_date"
            + " AND (oo.end_date IS NULL OR oo.end_date >= current_date)");
    assertPlan(
        "ix_property_offer_active_cover",
        "SELECT property_id, id, deal_type, status, sale_price, deposit_amount,"
            + " monthly_rent_amount, premium_amount FROM property_offer o"
            + " WHERE property_id IN (1, 2) AND o.status IN ('AVAILABLE','NEGOTIATING')");
    assertPlan(
        "ix_visit_coordination_visit_cover",
        "SELECT vc.id, vc.office_id, vc.status, vc.customer_id FROM visit_coordination vc"
            + " WHERE vc.id IN (1, 2)");
    assertPlan(
        "ix_customer_office_visible_cover",
        "SELECT oo.property_id, visible.name FROM property_owner_occupant oo"
            + " LEFT JOIN customer visible ON visible.office_id = 1"
            + " AND visible.id = oo.customer_id AND visible.deleted_at IS NULL"
            + " WHERE oo.office_id = 1 AND oo.property_id IN (1, 2)");
    assertPlan(
        "ix_task_related_property",
        "SELECT related_property_id FROM task WHERE related_property_id = 1");
  }

  private void assertPlan(String index, String sql) {
    List<String> plan =
        new TransactionTemplate(transactions)
            .execute(
                status -> {
                  jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
                  jdbcTemplate.execute("SET LOCAL enable_bitmapscan = off");
                  status.setRollbackOnly();
                  jdbcTemplate.update(
                      "UPDATE pg_catalog.pg_index SET indisvalid = false WHERE indrelid ="
                          + " (SELECT indrelid FROM pg_catalog.pg_index"
                          + " WHERE indexrelid = to_regclass(?)) AND indexrelid <> to_regclass(?)",
                      "public." + index,
                      "public." + index);
                  return jdbcTemplate.queryForList("EXPLAIN " + sql, String.class);
                });
    assertThat(String.join("\n", plan))
        .containsPattern("Index Only Scan using " + index + " on [^\\n]*\\n\\s+Index Cond: ");
  }
}
