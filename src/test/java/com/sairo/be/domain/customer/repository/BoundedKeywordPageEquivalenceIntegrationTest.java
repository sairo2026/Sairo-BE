package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class BoundedKeywordPageEquivalenceIntegrationTest extends CustomerIntegrationTestBase {

  private static final long SMALL_WINDOW = 50;
  private static final int[] SIZES = {25, 50, 100};
  private static final long[] OFFSETS = {0, 25, 50, 100, 125, 400};

  @Autowired private JdbcClient jdbcClient;

  private static List<Long> customerIds(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }

  @Test
  void 탐침_창을_넘는_고객_목록은_정확한_목록과_같은_쪽을_중복과_누락_없이_돌려준다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, updated_at) SELECT ?, '경계 고객 ' || g || CASE WHEN g % 3 = 0 THEN"
            + " ' 가' ELSE '' END, ?, 'test', 'test', current_date + 30,"
            + " now() - (g % 17) * interval '1 hour' FROM generate_series(1, 260) g",
        office, manager);
    jdbcTemplate.update(
        "UPDATE customer SET deleted_at = now() WHERE office_id = ? AND name LIKE '%고객 1_ %'",
        office);
    var repository = new CustomerReadRepository(jdbcClient, SMALL_WINDOW);
    List<ListSort> sorts =
        java.util.Arrays.asList(
            null, new ListSort("c.name", false), new ListSort("c.created_at", true));
    for (String keyword : new String[] {"경계", "경계 고객 1", "1", "12", "가"}) {
      for (boolean archived : new boolean[] {false, true}) {
        for (ListSort sort : sorts) {
          var filter = new CustomerReadRepository.ListFilter(keyword, null, archived, sort);
          for (int size : SIZES) {
            List<Long> seen = new ArrayList<>();
            for (long offset : OFFSETS) {
              var expected = repository.findKeywordPage(office, filter, size, offset);
              var actual = repository.findKeywordPageBounded(office, filter, size, offset);
              assertThat(customerIds(actual.rows()))
                  .as("keyword=%s archived=%s size=%d offset=%d", keyword, archived, size, offset)
                  .isEqualTo(customerIds(expected.rows()));
              assertThat(actual.total() > SMALL_WINDOW ? SMALL_WINDOW + 1 : actual.total())
                  .isEqualTo(Math.min(expected.total(), SMALL_WINDOW + 1));
              if (offset % size == 0) {
                seen.addAll(customerIds(actual.rows()));
              }
            }
            assertThat(seen).doesNotHaveDuplicates();
          }
        }
      }
    }
  }
}
