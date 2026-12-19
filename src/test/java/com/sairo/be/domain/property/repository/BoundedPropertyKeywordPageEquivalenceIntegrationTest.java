package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class BoundedPropertyKeywordPageEquivalenceIntegrationTest extends PropertyIntegrationTestBase {

  private static final long SMALL_WINDOW = 50;
  private static final int[] SIZES = {25, 50, 100};
  private static final long[] OFFSETS = {0, 25, 50, 100, 125, 400};

  @Autowired private JdbcClient jdbcClient;

  private static List<Long> propertyIds(List<PropertyReadRepository.ListRow> rows) {
    return rows.stream().map(PropertyReadRepository.ListRow::propertyId).toList();
  }

  @Test
  void 탐침_창을_넘는_매물_목록은_정확한_목록과_같은_쪽을_중복과_누락_없이_돌려준다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage, updated_at)
        SELECT ?, ?, '경계 매물 ' || n, '서울시', 'VACANT', ?, 'ACTIVE',
               now() - (n % 13) * interval '1 hour'
        FROM generate_series(1, 260) n
        """,
        office, categoryIdOf("APARTMENT"), owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE property SET deleted_at = now() WHERE office_id = ? AND name LIKE '%매물 2_ %'",
        office);
    var repository = new PropertyReadRepository(jdbcClient, SMALL_WINDOW);
    List<ListSort> sorts = java.util.Arrays.asList(null, new ListSort("p.name", false));
    for (String keyword : new String[] {"경계", "매물 1", "1", "12"}) {
      for (boolean archived : new boolean[] {false, true}) {
        for (ListSort sort : sorts) {
          var filter =
              new PropertyReadRepository.ListFilter(
                  keyword, null, null, null, null, null, null, null, null, null, archived, sort,
                  null);
          for (int size : SIZES) {
            for (long offset : OFFSETS) {
              var expected = repository.findKeywordPage(office, filter, size, offset);
              var actual = repository.findKeywordPageBounded(office, filter, size, offset);
              assertThat(propertyIds(actual.rows()))
                  .as("keyword=%s archived=%s size=%d offset=%d", keyword, archived, size, offset)
                  .isEqualTo(propertyIds(expected.rows()));
              assertThat(Math.min(actual.total(), SMALL_WINDOW + 1))
                  .isEqualTo(Math.min(expected.total(), SMALL_WINDOW + 1));
            }
          }
        }
      }
    }
  }
}
