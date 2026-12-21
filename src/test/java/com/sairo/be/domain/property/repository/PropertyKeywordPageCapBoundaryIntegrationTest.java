package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class PropertyKeywordPageCapBoundaryIntegrationTest extends PropertyIntegrationTestBase {

  private static final int[] SIZES = {25, 100};
  private static final long[] OFFSETS = {0, 25, 9_975, 10_000, 12_000};

  @Autowired private JdbcClient jdbcClient;

  private static List<Long> propertyIds(List<PropertyReadRepository.ListRow> rows) {
    return rows.stream().map(PropertyReadRepository.ListRow::propertyId).toList();
  }

  private long officeWith(int matches) {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage, updated_at)
        SELECT ?, ?, '상한경계 매물 ' || n, '서울시', 'VACANT', ?, 'ACTIVE',
               now() - (n % 997) * interval '1 minute'
        FROM generate_series(1, ?) n
        """,
        office, categoryIdOf("APARTMENT"), owner.membership().getId(), matches);
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        SELECT ?, ?, '무관 ' || n, '서울시', 'VACANT', ?, 'ACTIVE'
        FROM generate_series(1, 300) n
        """,
        office,
        categoryIdOf("APARTMENT"),
        owner.membership().getId());
    return office;
  }

  private void verifyBoundary(int matches) {
    long office = officeWith(matches);
    var repository = new PropertyReadRepository(jdbcClient);
    var filter =
        new PropertyReadRepository.ListFilter(
            "상한경계 매물", null, null, null, null, null, null, null, null, null, false, null, null);
    for (int size : SIZES) {
      for (long offset : OFFSETS) {
        var exact = repository.findKeywordPage(office, filter, size, offset);
        var bounded = repository.findKeywordPageBounded(office, filter, size, offset);
        assertThat(propertyIds(bounded.rows()))
            .as("matches=%d size=%d offset=%d", matches, size, offset)
            .isEqualTo(propertyIds(exact.rows()));
        assertThat(exact.total()).isEqualTo(matches);
        if (matches <= BoundedCount.MAX_LIMIT) {
          assertThat(bounded.total()).isEqualTo(matches);
        } else {
          assertThat(bounded.total()).isEqualTo(BoundedCount.MAX_LIMIT + 1L);
        }
      }
    }
  }

  @Test
  void 일치가_9999건이면_총건수와_쪽이_정확한_목록과_같다() {
    verifyBoundary(9_999);
  }

  @Test
  void 일치가_10000건이면_총건수와_쪽이_정확한_목록과_같다() {
    verifyBoundary(10_000);
  }

  @Test
  void 일치가_10001건이면_총건수는_상한_하나_위로_표시되고_쪽은_정확한_목록과_같다() {
    verifyBoundary(10_001);
  }
}
