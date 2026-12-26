package com.sairo.be.domain.property.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.repository.PropertyImportRepository;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class PropertyImportCandidatePlanIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private PropertyImportRepository propertyImportRepository;

  private long apartmentCategoryId() {
    Long id =
        jdbcTemplate.queryForObject(
            "SELECT id FROM property_category WHERE code = 'APARTMENT' AND office_id IS NULL",
            Long.class);
    return id == null ? -1 : id;
  }

  private void seedProperties(long officeId, long managerId, int rows) {
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
            + " managing_membership_id, registration_stage) SELECT ?, ?, '후보 매물 ' || n,"
            + " '서울시 가상구 가상로 ' || (n % 3000) || '번지', 'VACANT', ?, 'ACTIVE' FROM"
            + " generate_series(1, ?) n",
        officeId, apartmentCategoryId(), managerId, rows);
    jdbcTemplate.execute("ANALYZE property");
  }

  @Test
  void 주소_후보_조회는_번호_순서로_사무소_매물을_훑지_않고_주소_키로_좁힌다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    seedProperties(officeId, owner.membership().getId(), 30000);

    List<String> keys = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      keys.add("서울시가상구가상로" + i + "번지");
    }
    long started = System.nanoTime();
    var rows = propertyImportRepository.findMatchCandidates(officeId, keys, 4);
    long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

    assertThat(elapsedMillis).isLessThan(5_000);
    assertThat(rows).isNotEmpty();
    assertThat(rows).extracting(PropertyImportRepository.MatchRow::propertyId).isSorted();
    assertThat(rows)
        .extracting(PropertyImportRepository.MatchRow::normalizedAddress)
        .allMatch(keys::contains);
    assertThat(rows.stream().filter(row -> row.normalizedAddress().equals(keys.get(1))).count())
        .isEqualTo(4);
  }

  @Test
  void 주소_후보_조회는_주소마다_번호가_빠른_매물부터_상한만큼만_돌려준다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    seedProperties(officeId, owner.membership().getId(), 9000);

    var rows = propertyImportRepository.findMatchCandidates(officeId, List.of("서울시가상구가상로7번지"), 2);

    assertThat(rows).hasSize(2);
    assertThat(rows).extracting(PropertyImportRepository.MatchRow::propertyId).isSorted();
    long smallestMatching =
        jdbcTemplate.queryForObject(
            "SELECT min(id) FROM property WHERE office_id = ? AND address =" + " '서울시 가상구 가상로 7번지'",
            Long.class,
            officeId);
    assertThat(rows.get(0).propertyId()).isEqualTo(smallestMatching);
  }
}
