package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class CustomerSummaryIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private JdbcClient jdbcClient;

  @Test
  void 요약은_고객_변경_뒤에도_재계산과_같고_무효이면_기존_탐침과_같은_결과를_낸다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long otherOffice = other.office().getId();
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      ids.add(insertCustomer(office, manager, "요약 고객 " + i));
    }
    insertCustomer(otherOffice, other.membership().getId(), "요약 고객 외부");
    assertSummary(office);
    assertSummary(otherOffice);

    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        ids.get(0));
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        ids.get(1));
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", ids.get(2));
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", ids.get(0));
    jdbcTemplate.update("UPDATE customer SET deleted_at = NULL WHERE id = ?", ids.get(0));
    jdbcTemplate.update("DELETE FROM customer WHERE id = ?", ids.get(3));
    jdbcTemplate.update(
        "UPDATE customer SET office_id = ?, managing_membership_id = ? WHERE id = ?",
        otherOffice,
        other.membership().getId(),
        ids.get(4));
    assertSummary(office);
    assertSummary(otherOffice);
    assertThat(summaryOf(office, "active_count", "active_delta")).isEqualTo(5);
    assertThat(summaryOf(office, "no_relation_count", "no_relation_delta")).isEqualTo(3);

    var narrow = new CustomerReadRepository(jdbcClient, 1_000_000, 3, 3, 0);
    var wide = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, 20_000, 0);
    var filter = new CustomerReadRepository.ListFilter("요약", "OTHER", false, null);
    var summaryNarrow = narrow.findKeywordPage(office, filter, 10, 0);
    var summaryWide = wide.findKeywordPage(office, filter, 10, 0);
    jdbcTemplate.update("UPDATE customer_summary_state SET valid = false");
    try {
      var probeNarrow = narrow.findKeywordPage(office, filter, 10, 0);
      var probeWide = wide.findKeywordPage(office, filter, 10, 0);
      assertThat(ids(summaryNarrow.rows())).isEqualTo(ids(probeNarrow.rows()));
      assertThat(summaryNarrow.total()).isEqualTo(probeNarrow.total());
      assertThat(ids(summaryWide.rows())).isEqualTo(ids(probeWide.rows()));
      assertThat(summaryWide.total()).isEqualTo(probeWide.total());
      assertThat(narrow.countList(office, filter)).isEqualTo(probeNarrow.total());
    } finally {
      jdbcTemplate.update("UPDATE customer_summary_state SET valid = true");
    }
    assertThat(ids(summaryWide.rows()))
        .containsExactlyInAnyOrder(ids.get(5), ids.get(6), ids.get(7));
  }

  @Test
  void 변동분이_임계에_닿으면_같은_문장_끝에서_합쳐지고_다른_사무소는_변하지_않는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long otherOffice = other.office().getId();
    long manager = owner.membership().getId();
    long beforeOther = summaryOf(otherOffice, "active_count", "active_delta");
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '대량 고객 ' || g, ?, 'test', 'test',"
            + " current_date + 30 FROM generate_series(1, 2500) g",
        office,
        manager);
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM customer_summary_delta", Long.class))
        .isLessThan(2000);
    assertSummary(office);
    assertThat(summaryOf(office, "active_count", "active_delta")).isEqualTo(2500);
    assertThat(summaryOf(office, "no_relation_count", "no_relation_delta")).isEqualTo(2500);
    assertThat(summaryOf(otherOffice, "active_count", "active_delta")).isEqualTo(beforeOther);
    jdbcTemplate.update("DELETE FROM customer WHERE office_id = ?", office);
    assertSummary(office);
    assertThat(summaryOf(office, "active_count", "active_delta")).isZero();
  }

  private void assertSummary(long office) {
    Long actualActive =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM customer WHERE office_id = ? AND deleted_at IS NULL",
            Long.class,
            office);
    Long actualNone =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM customer WHERE office_id = ? AND deleted_at IS NULL"
                + " AND NOT has_role_relation",
            Long.class,
            office);
    assertThat(summaryOf(office, "active_count", "active_delta")).isEqualTo(actualActive);
    assertThat(summaryOf(office, "no_relation_count", "no_relation_delta")).isEqualTo(actualNone);
  }

  private long summaryOf(long office, String countColumn, String deltaColumn) {
    return jdbcTemplate.queryForObject(
        "SELECT (SELECT coalesce(max("
            + countColumn
            + "), 0) FROM customer_summary_count WHERE office_id = ?)"
            + " + (SELECT coalesce(sum("
            + deltaColumn
            + "), 0) FROM customer_summary_delta WHERE office_id = ?)",
        Long.class,
        office,
        office);
  }

  private static List<Long> ids(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }
}
