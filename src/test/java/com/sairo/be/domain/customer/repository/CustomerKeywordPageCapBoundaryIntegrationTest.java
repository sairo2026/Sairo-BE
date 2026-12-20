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
class CustomerKeywordPageCapBoundaryIntegrationTest extends CustomerIntegrationTestBase {

  private static final int[] SIZES = {25, 100};
  private static final long[] OFFSETS = {0, 25, 9_975, 10_000, 12_000};

  @Autowired private JdbcClient jdbcClient;

  private static List<Long> customerIds(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }

  private long officeWith(int matches, int unrelated) {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, updated_at) SELECT ?, '상한경계 고객 ' || g, ?, 'test', 'test',"
            + " current_date + 30, now() - (g % 997) * interval '1 minute'"
            + " FROM generate_series(1, ?) g",
        office, owner.membership().getId(), matches);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '무관 ' || g, ?, 'test', 'test', current_date + 30"
            + " FROM generate_series(1, ?) g",
        office,
        owner.membership().getId(),
        unrelated);
    return office;
  }

  private void verifyBoundary(int matches) {
    verifyBoundary(matches, 300);
  }

  private void verifyBoundary(int matches, int unrelated) {
    long office = officeWith(matches, unrelated);
    var repository = new CustomerReadRepository(jdbcClient);
    var filter = new CustomerReadRepository.ListFilter("상한경계 고객", null, false, null);
    for (int size : SIZES) {
      for (long offset : OFFSETS) {
        var exact = repository.findKeywordPage(office, filter, size, offset);
        var bounded = repository.findKeywordPageBounded(office, filter, size, offset);
        assertThat(customerIds(bounded.rows()))
            .as("matches=%d size=%d offset=%d", matches, size, offset)
            .isEqualTo(customerIds(exact.rows()));
        assertThat(exact.total()).isEqualTo(matches);
        if (matches <= BoundedCount.MAX_LIMIT) {
          assertThat(bounded.total()).isEqualTo(matches);
        } else {
          assertThat(bounded.total()).isGreaterThan(BoundedCount.MAX_LIMIT);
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
  void 일치가_3000건이고_최신_행이_모두_무관해도_정렬_앞부분이_부족하면_정확한_목록과_같다() {
    verifyBoundary(3_000, 5_000);
  }

  @Test
  void 일치가_3000건이고_최신_행에_일치가_많으면_정렬_앞부분으로_채워도_정확한_목록과_같다() {
    verifyBoundary(3_000, 300);
  }

  @Test
  void 일치가_12000건이고_최신_행에_일치가_많으면_총건수는_상한_위로_표시되고_쪽은_같다() {
    verifyBoundary(12_000, 300);
  }

  @Test
  void 일치가_12000건이고_최신_행이_모두_무관해도_총건수는_상한_위로_표시되고_쪽은_같다() {
    verifyBoundary(12_000, 5_000);
  }

  @Test
  void 일치가_10001건이면_총건수는_상한_하나_위로_표시되고_쪽은_정확한_목록과_같다() {
    verifyBoundary(10_001);
  }
}
