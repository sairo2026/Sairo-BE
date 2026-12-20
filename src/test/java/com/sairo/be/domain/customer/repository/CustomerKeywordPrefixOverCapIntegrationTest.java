package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class CustomerKeywordPrefixOverCapIntegrationTest extends CustomerIntegrationTestBase {

  private static final int ROWS = 12_000;

  @Autowired private JdbcClient jdbcClient;

  private static List<Long> ids(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }

  @Test
  void 일치가_상한을_넘으면_총건수는_상한_다음_값이고_앞부분_쪽은_정확한_쪽과_같다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, updated_at, deleted_at)"
            + " SELECT ?, '상한초과 고객 ' || g, ?, 'test', 'test', current_date + 30,"
            + " now() - g * interval '1 second',"
            + " CASE WHEN g % 13 = 0 THEN now() ELSE NULL END"
            + " FROM generate_series(1, ?) g",
        office, manager, ROWS);
    var repository = new CustomerReadRepository(jdbcClient);
    var filter = new CustomerReadRepository.ListFilter("상한초과 고객", null, false, null);
    for (int[] window :
        new int[][] {
          {25, 0}, {25, 480}, {25, 500}, {25, 1000}, {25, 1950}, {25, 1975}, {25, 3000}, {25, 9000}
        }) {
      var bounded = repository.findKeywordPageBounded(office, filter, window[0], window[1]);
      List<Long> expected =
          jdbcTemplate.queryForList(
              "SELECT id FROM customer WHERE office_id = ? AND deleted_at IS NULL"
                  + " AND lower(name) LIKE '%상한초과 고객%'"
                  + " ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?",
              Long.class, office, window[0], window[1]);
      assertThat(ids(bounded.rows())).as("offset=%d", window[1]).isEqualTo(expected);
      if (window[1] + window[0] <= 2_000) {
        assertThat(bounded.total())
            .as("offset=%d 앞부분 쪽의 총건수는 상한 다음 값", window[1])
            .isEqualTo(BoundedCount.MAX_LIMIT + 1);
      } else {
        assertThat(bounded.total())
            .as("offset=%d 깊은 쪽의 총건수는 상한을 넘어야 한다", window[1])
            .isGreaterThan(BoundedCount.MAX_LIMIT);
      }
    }
  }
}
