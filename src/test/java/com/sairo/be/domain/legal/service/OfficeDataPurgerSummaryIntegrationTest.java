package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 사무소 데이터 파기가 관계 행을 대량으로 지울 때 고객 요약이 재계산과 같고 다른 사무소에 영향이 없는지 확인한다. */
@IntegrationTest
class OfficeDataPurgerSummaryIntegrationTest extends VisitOutcomeTestBase {

  private static final int SMALL = 4000;
  private static final int LARGE = 8000;
  private static final long TIME_LIMIT_MILLIS = 60_000;

  @Autowired private OfficeDataPurger purger;
  @Autowired private PlatformTransactionManager transactionManager;

  private void seedCustomers(long officeId, long membershipId, String prefix, int count) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, ? || ' ' || g, ?, 'test', 'test', current_date + 30"
            + " FROM generate_series(1, ?) g",
        officeId,
        prefix,
        membershipId,
        count);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min, price_max)"
            + " SELECT id, 'SALE', 1, 2 FROM customer WHERE office_id = ? AND name LIKE ?",
        officeId,
        prefix + " %");
  }

  private long mismatches(long officeId) {
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            """
            SELECT
              (SELECT count(*) FILTER (WHERE deleted_at IS NULL) FROM customer WHERE office_id = ?) AS actual_active,
              (SELECT count(*) FILTER (WHERE deleted_at IS NULL AND NOT has_role_relation)
                 FROM customer WHERE office_id = ?) AS actual_none,
              coalesce((SELECT active_count FROM customer_summary_count WHERE office_id = ?), 0)
                + coalesce((SELECT sum(active_delta) FROM customer_summary_delta WHERE office_id = ?), 0) AS summary_active,
              coalesce((SELECT no_relation_count FROM customer_summary_count WHERE office_id = ?), 0)
                + coalesce((SELECT sum(no_relation_delta) FROM customer_summary_delta WHERE office_id = ?), 0) AS summary_none
            """,
            officeId,
            officeId,
            officeId,
            officeId,
            officeId,
            officeId);
    long active = ((Number) row.get("actual_active")).longValue();
    long none = ((Number) row.get("actual_none")).longValue();
    long summaryActive = ((Number) row.get("summary_active")).longValue();
    long summaryNone = ((Number) row.get("summary_none")).longValue();
    return (active == summaryActive ? 0 : 1) + (none == summaryNone ? 0 : 1);
  }

  private long purgeMillis(long officeId) {
    long start = System.nanoTime();
    purger.execute(officeId, Instant.now());
    return (System.nanoTime() - start) / 1_000_000;
  }

  @Test
  void 관계_행이_수만_건인_사무소를_지워도_요약은_재계산과_같고_다른_사무소는_그대로다() throws Exception {
    SelectionFixture small = confirmed();
    SelectionFixture large = confirmed();
    SelectionFixture bystander = confirmed();
    long smallOffice = small.base().owner().office().getId();
    long largeOffice = large.base().owner().office().getId();
    long otherOffice = bystander.base().owner().office().getId();
    seedCustomers(smallOffice, small.base().owner().membership().getId(), "작은삭제", SMALL);
    seedCustomers(largeOffice, large.base().owner().membership().getId(), "큰삭제", LARGE);
    seedCustomers(otherOffice, bystander.base().owner().membership().getId(), "이웃", 300);
    jdbcTemplate.execute("SELECT sairo_customer_summary_compact(true)");
    long otherActive = count("SELECT count(*) FROM customer WHERE office_id = ?", otherOffice);
    assertThat(mismatches(smallOffice)).isZero();
    assertThat(mismatches(largeOffice)).isZero();
    assertThat(mismatches(otherOffice)).isZero();

    long smallMillis = purgeMillis(smallOffice);
    long largeMillis = purgeMillis(largeOffice);
    System.out.println(
        "[사무소 파기 시간] 관계 행 "
            + SMALL
            + "건 "
            + smallMillis
            + "ms, "
            + LARGE
            + "건 "
            + largeMillis
            + "ms, 비율 "
            + String.format("%.2f", (double) largeMillis / Math.max(1, smallMillis)));

    assertThat(smallMillis).isLessThan(TIME_LIMIT_MILLIS);
    assertThat(largeMillis).isLessThan(TIME_LIMIT_MILLIS);
    for (long office : List.of(smallOffice, largeOffice)) {
      assertThat(count("SELECT count(*) FROM customer WHERE office_id = ?", office)).isZero();
      assertThat(
              count(
                  "SELECT count(*) FROM customer_demand_condition d WHERE NOT EXISTS (SELECT 1 FROM"
                      + " customer c WHERE c.id = d.customer_id)"))
          .isZero();
      assertThat(mismatches(office)).isZero();
      assertThat(
              count(
                      "SELECT coalesce(sum(active_delta), 0) + coalesce(sum(no_relation_delta), 0) FROM"
                          + " customer_summary_delta WHERE office_id = ?",
                      office)
                  + count(
                      "SELECT coalesce(sum(active_count), 0) + coalesce(sum(no_relation_count), 0)"
                          + " FROM customer_summary_count WHERE office_id = ?",
                      office))
          .as("지운 사무소의 요약과 변동분 합계는 0으로 상쇄된다")
          .isZero();
    }
    assertThat(count("SELECT count(*) FROM customer WHERE office_id = ?", otherOffice))
        .isEqualTo(otherActive);
    assertThat(mismatches(otherOffice)).isZero();
    jdbcTemplate.execute("SELECT sairo_customer_summary_compact(true)");
    assertThat(mismatches(smallOffice)).isZero();
    assertThat(mismatches(largeOffice)).isZero();
    assertThat(mismatches(otherOffice)).isZero();
  }

  @Test
  void 파기_도중_실패해_롤백되면_요약은_재계산과_같다() throws Exception {
    SelectionFixture target = confirmed();
    long office = target.base().owner().office().getId();
    seedCustomers(office, target.base().owner().membership().getId(), "롤백삭제", SMALL);
    jdbcTemplate.execute("SELECT sairo_customer_summary_compact(true)");
    long before = count("SELECT count(*) FROM customer WHERE office_id = ?", office);
    assertThat(mismatches(office)).isZero();

    TransactionTemplate template = new TransactionTemplate(transactionManager);
    assertThatThrownBy(
            () ->
                template.executeWithoutResult(
                    status -> {
                      purger.execute(office, Instant.now());
                      throw new IllegalStateException("파기 도중 의도한 실패");
                    }))
        .isInstanceOf(IllegalStateException.class);

    assertThat(count("SELECT count(*) FROM customer WHERE office_id = ?", office))
        .isEqualTo(before);
    assertThat(mismatches(office)).isZero();
    jdbcTemplate.execute("SELECT sairo_customer_summary_compact(true)");
    assertThat(mismatches(office)).isZero();
  }
}
