package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.repository.VisitCoordinationReadRepository;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class VisitCoordinationListQueryPlanIntegrationTest extends VisitIntegrationTestBase {

  @Autowired private VisitCoordinationReadRepository readRepository;

  private void seedCoordinations(TestData.Staff staff, int rows) {
    long officeId = staff.office().getId();
    long membershipId = staff.membership().getId();
    long customerId = insertCustomer(officeId, membershipId, "목록고객");
    jdbcTemplate.update(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date, created_at, updated_at)"
            + " SELECT ?, ?, ?, 'TIME_COLLECTING', DATE '2026-12-01', DATE '2026-12-05',"
            + " now() - g * interval '1 minute', now() - (g % 97) * interval '1 minute'"
            + " FROM generate_series(1, ?) g",
        officeId, customerId, membershipId, rows);
  }

  @Test
  void 목록_조회는_사무소별_수정_시각_인덱스로_정렬_없이_첫_페이지를_읽는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seedCoordinations(owner, 2000);
    seedCoordinations(other, 2000);
    jdbcTemplate.execute("ANALYZE visit_coordination");
    long officeId = owner.office().getId();

    List<VisitCoordinationReadRepository.ListRow> page =
        readRepository.findPage(officeId, null, List.of(), null, 25, 0);

    assertThat(page).hasSize(25);
    for (int i = 1; i < page.size(); i++) {
      var previous = page.get(i - 1);
      var current = page.get(i);
      assertThat(
              previous.updatedAt().isAfter(current.updatedAt())
                  || (previous.updatedAt().equals(current.updatedAt())
                      && previous.id() > current.id()))
          .isTrue();
    }
    String plan =
        String.join(
            "\n",
            jdbcTemplate.queryForList(
                "EXPLAIN SELECT id, customer_id, manager_membership_id, status,"
                    + " period_start_date, period_end_date, created_at, updated_at, version"
                    + " FROM visit_coordination WHERE office_id = ?"
                    + " ORDER BY updated_at DESC, id DESC LIMIT 25 OFFSET 0",
                String.class,
                officeId));
    assertThat(plan).contains("ix_visit_coordination_office_updated").doesNotContain("Sort");
  }
}
