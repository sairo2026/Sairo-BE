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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ContractListCountQueryPlanIntegrationTest extends ContractIntegrationTestBase {

  private static final int ROWS = 5000;
  private static final int EXCLUDED = 40;

  @Autowired private ContractReadRepository readRepository;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private PlatformTransactionManager transactions;

  @Test
  void 좁은_부분색인을_제거하면_기존_목록_색인으로_같은_건수를_센다() throws Exception {
    seed(officeId, ownerMembership, property);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seed(
        other.office().getId(),
        other.membership().getId(),
        addressedProperty(cookieOf(other), "다른 사무소 매물", "가상시 가상로 2"));
    jdbcTemplate.execute("VACUUM (ANALYZE) contract");

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("DROP INDEX public.ix_contract_active_office_count");
              assertCountPlan("ix_contract_office_created_active");
              assertThat(readRepository.count(filter(null, false))).isEqualTo(ROWS - EXCLUDED);
            });
    assertCountPlan("ix_contract_active_office_count");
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
  void 이행으로_만든_좁은_부분색인은_해당_사무소의_유효한_계약만_센다() throws Exception {
    seed(officeId, ownerMembership, property);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seed(
        other.office().getId(),
        other.membership().getId(),
        addressedProperty(cookieOf(other), "다른 사무소 매물", "가상시 가상로 3"));
    jdbcTemplate.execute("VACUUM (ANALYZE) contract");
    assertCountPlan("ix_contract_active_office_count");
    assertThat(readRepository.count(filter(null, false))).isEqualTo(ROWS - EXCLUDED);
    assertThat(readRepository.count(filter(null, true))).isEqualTo(ROWS);
  }

  private void assertCountPlan(String index) {
    List<String> lines =
        jdbcClient
            .sql("EXPLAIN " + ContractReadRepository.LISTED_COUNT_SQL)
            .param("office", officeId)
            .query(String.class)
            .list();
    assertThat(String.join("\n", lines))
        .contains("Index Only Scan using " + index)
        .doesNotContain("Seq Scan")
        .doesNotContain("Sort");
  }

  private ListFilter filter(String status, boolean includeExcluded) {
    return new ListFilter(officeId, status, null, null, includeExcluded, null, today(), null);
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
