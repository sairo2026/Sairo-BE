package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PropertyDuplicateLookupIntegrationTest extends PropertyIntegrationTestBase {

  private static final int ADDRESSES = 50;
  private static final int UNITS = 200;

  @Autowired private PlatformTransactionManager transactions;
  @Autowired private PropertyReadRepository repository;

  private void rolledBack(Runnable work) {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              work.run();
            });
  }

  private long property(TestData.Staff staff, String address, String detail, boolean deleted) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO property (office_id, category_id, name, address, address_detail,"
            + " occupancy_status, managing_membership_id, registration_stage, deleted_at)"
            + " VALUES (?, ?, '합성매물', ?, ?, 'VACANT', ?, 'ACTIVE',"
            + " CASE WHEN ? THEN now() END) RETURNING id",
        Long.class,
        staff.office().getId(),
        categoryIdOf("APARTMENT"),
        address,
        detail,
        staff.membership().getId(),
        deleted);
  }

  private void fill(TestData.Staff staff) {
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, address_detail,
                              occupancy_status, managing_membership_id, registration_stage)
        SELECT ?, ?, '합성매물 ' || a || '-' || u, '합성시 시험구 견본로 ' || a,
               (u / 50 + 101) || '동 ' || (u % 50 + 101) || '호', 'VACANT', ?, 'ACTIVE'
        FROM generate_series(1, ?) a, generate_series(0, ?) u
        """,
        staff.office().getId(),
        categoryIdOf("APARTMENT"),
        staff.membership().getId(),
        ADDRESSES,
        UNITS - 1);
    jdbcTemplate.queryForList(
        "SELECT gin_clean_pending_list('ix_property_address_detail_key_trgm')");
    jdbcTemplate.execute("ANALYZE property");
  }

  private long scans(String index) {
    return jdbcTemplate.queryForObject(
        "SELECT pg_stat_get_xact_numscans(CAST(? AS regclass))", Long.class, index);
  }

  private long readEntries(String index) {
    return jdbcTemplate.queryForObject(
        "SELECT pg_stat_get_xact_tuples_returned(CAST(? AS regclass))", Long.class, index);
  }

  private List<Long> ids(
      TestData.Staff staff, String address, String detail, Long excluded, boolean exactDetail) {
    return repository
        .findDuplicates(staff.office().getId(), address, detail, excluded, exactDetail)
        .stream()
        .map(PropertyReadRepository.DuplicateRow::propertyId)
        .toList();
  }

  @Test
  void 같은_주소는_공백과_대소문자를_빼고_자기_사무소의_보관하지_않은_매물에서만_찾는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var neighbour = newStaff(OfficeMembershipRole.OWNER);
    rolledBack(
        () -> {
          long first = property(owner, "합성시 Main로 1", "101동 101호", false);
          long spaced = property(owner, " 합성시  MAIN로1", "101동101호", false);
          long otherUnit = property(owner, "합성시 Main로 1", "101동 102호", false);
          long blankUnit = property(owner, "합성시 Main로 1", null, false);
          property(owner, "합성시 Main로 1", "101동 101호", true);
          property(owner, "합성시 Main로 11", "101동 101호", false);
          property(neighbour, "합성시 Main로 1", "101동 101호", false);

          assertThat(ids(owner, "합성시 main로 1", "101 동 101 호", null, true))
              .containsExactly(first, spaced);
          assertThat(ids(owner, "합성시 main로 1", "101 동 101 호", first, true)).containsExactly(spaced);
          assertThat(ids(owner, "합성시 main로 1", "101 동 101 호", null, false))
              .containsExactly(first, spaced);
          assertThat(ids(owner, "합성시 main로 1", null, null, true)).containsExactly(blankUnit);
          assertThat(ids(owner, "합성시 main로 1", " ", null, false))
              .containsExactly(first, spaced, otherUnit, blankUnit);
          assertThat(ids(owner, "합성시 main로 1", null, otherUnit, false))
              .containsExactly(first, spaced, blankUnit);
          assertThat(ids(owner, "합성시 main로 2", "101동 101호", null, true)).isEmpty();
          assertThat(
                  repository
                      .findDuplicates(
                          owner.office().getId(), "합성시 Main로 1", "101동 102호", null, true)
                      .getFirst())
              .isEqualTo(
                  new PropertyReadRepository.DuplicateRow(
                      otherUnit, "합성시 Main로 1", "101동 102호", "아파트", "ACTIVE"));
        });
  }

  @Test
  void 공용_계획으로_찾아도_다른_사무소에_쌓인_매물은_읽지_않는다() {
    assertReadsOwnAddressOnly("SET LOCAL plan_cache_mode = 'force_generic_plan'");
  }

  @Test
  void 줄을_읽는_값이_비싸도_다른_사무소의_상세_주소_색인을_쓰지_않는다() {
    assertReadsOwnAddressOnly(
        "SET LOCAL plan_cache_mode = 'force_generic_plan'; SET LOCAL cpu_tuple_cost = 1");
  }

  private void assertReadsOwnAddressOnly(String settings) {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var neighbours =
        List.of(
            newStaff(OfficeMembershipRole.OWNER),
            newStaff(OfficeMembershipRole.OWNER),
            newStaff(OfficeMembershipRole.OWNER));
    rolledBack(
        () -> {
          fill(owner);
          jdbcTemplate.execute(settings);
          for (TestData.Staff neighbour : neighbours) {
            fill(neighbour);
            long detailScans = scans("ix_property_address_detail_key_trgm");
            long addressEntries = readEntries("ix_property_office_address_key");
            assertThat(ids(owner, "합성시 시험구 견본로 7", "102동 117호", null, true)).hasSize(1);
            assertThat(scans("ix_property_address_detail_key_trgm")).isEqualTo(detailScans);
            assertThat(readEntries("ix_property_office_address_key") - addressEntries)
                .isEqualTo(UNITS);
          }
        });
  }
}
