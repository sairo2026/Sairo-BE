package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.contract.repository.ContractReadRepository;
import com.sairo.be.domain.contract.repository.ContractReadRepository.ListFilter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class ContractListCountQueryPlanIntegrationTest extends ContractIntegrationTestBase {

  private static final int ROWS = 5000;
  private static final int EXCLUDED = 40;

  @Autowired private ContractReadRepository readRepository;
  @Autowired private JdbcClient jdbcClient;

  @Test
  void 조건_없는_계약_건수는_계약_표를_훑지_않고_목록_색인만_읽는다() throws Exception {
    seed(officeId, ownerMembership, property);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seed(
        other.office().getId(),
        other.membership().getId(),
        addressedProperty(cookieOf(other), "다른 사무소 매물", "가상시 가상로 2"));
    jdbcTemplate.execute("VACUUM (ANALYZE) contract");

    List<String> lines =
        jdbcClient
            .sql("EXPLAIN " + ContractReadRepository.LISTED_COUNT_SQL)
            .param("office", officeId)
            .query(String.class)
            .list();

    assertThat(String.join("\n", lines))
        .contains("Index Only Scan using ix_contract_office_created_active")
        .doesNotContain("Seq Scan")
        .doesNotContain("Sort");
    assertThat(readRepository.count(filter(null, false))).isEqualTo(ROWS - EXCLUDED);
    assertThat(readRepository.count(filter(null, true))).isEqualTo(ROWS);
    assertThat(readRepository.count(filter("SIGNED", false))).isEqualTo(ROWS - EXCLUDED);
    assertThat(readRepository.count(filter("DRAFT", false))).isZero();
  }

  @Test
  void 정리되지_않은_변경이_있어도_계약_건수는_표를_직접_센_값과_같다() throws Exception {
    seed(officeId, ownerMembership, property);
    jdbcTemplate.execute("VACUUM (ANALYZE) contract");
    seed(officeId, ownerMembership, property);
    jdbcTemplate.update(
        "DELETE FROM contract WHERE id IN (SELECT id FROM contract WHERE office_id = ?"
            + " AND duplicate_excluded_at IS NULL ORDER BY id LIMIT 7)",
        officeId);

    Long direct =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FILTER (WHERE duplicate_excluded_at IS NULL) FROM contract"
                + " WHERE office_id = ?",
            Long.class,
            officeId);

    assertThat(direct).isLessThan(2L * ROWS - EXCLUDED);
    assertThat(readRepository.count(filter(null, false))).isEqualTo(direct);
    assertThat(readRepository.count(filter("SIGNED", false))).isEqualTo(direct);
  }

  @Test
  void 좁은_부분색인은_유효한_사무소_계약만_세고_제거해도_값은_같다() throws Exception {
    seed(officeId, ownerMembership, property);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seed(
        other.office().getId(),
        other.membership().getId(),
        addressedProperty(cookieOf(other), "다른 사무소 매물", "가상시 가상로 3"));
    jdbcTemplate.execute(
        "CREATE INDEX ix_contract_active_office_count ON contract (office_id) WHERE"
            + " duplicate_excluded_at IS NULL");
    try {
      jdbcTemplate.execute("VACUUM (ANALYZE) contract");
      List<String> lines =
          jdbcClient
              .sql("EXPLAIN " + ContractReadRepository.LISTED_COUNT_SQL)
              .param("office", officeId)
              .query(String.class)
              .list();
      assertThat(String.join("\n", lines))
          .contains("Index Only Scan using ix_contract_active_office_count")
          .doesNotContain("Seq Scan")
          .doesNotContain("Sort");
      assertThat(readRepository.count(filter(null, false))).isEqualTo(ROWS - EXCLUDED);
      assertThat(readRepository.count(filter(null, true))).isEqualTo(ROWS);
    } finally {
      jdbcTemplate.execute("DROP INDEX ix_contract_active_office_count");
    }
    assertThat(readRepository.count(filter(null, false))).isEqualTo(ROWS - EXCLUDED);
  }

  private ListFilter filter(String status, boolean includeExcluded) {
    return new ListFilter(officeId, status, null, null, includeExcluded, null, today());
  }

  private void seed(long office, long manager, long propertyId) {
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date, sale_price,"
            + " balance_due_date, created_at) SELECT ?, ?, 'SALE', ?, 'SIGNED', '가상매도인',"
            + " '가상매수인', current_date, 300000000, current_date,"
            + " now() - (g % 700) * interval '1 day' FROM generate_series(1, ?) g",
        office, propertyId, manager, ROWS);
    jdbcTemplate.update(
        "UPDATE contract SET duplicate_excluded_at = now(), duplicate_of_contract_id ="
            + " (SELECT max(id) FROM contract WHERE office_id = ?), duplicate_exclusion_reason ="
            + " '중복', duplicate_excluded_by_membership_id = ? WHERE id IN (SELECT id FROM"
            + " contract WHERE office_id = ? ORDER BY id LIMIT ?)",
        office,
        manager,
        office,
        EXCLUDED);
  }
}
