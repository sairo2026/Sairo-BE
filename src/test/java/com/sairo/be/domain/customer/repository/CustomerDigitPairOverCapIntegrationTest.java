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
class CustomerDigitPairOverCapIntegrationTest extends CustomerIntegrationTestBase {

  private static final String KEYWORD = "번호 12";

  @Autowired private JdbcClient jdbcClient;

  private static List<Long> ids(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }

  private long seed() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
            + " data_purpose, retention_until, updated_at) SELECT ?, '번호 시험 ' || g,"
            + " '010-12' || lpad((g % 100)::text, 2, '0') || '-0000', ?, 'test', 'test',"
            + " current_date + 30, now() - g * interval '1 second'"
            + " FROM generate_series(1, 12000) g",
        office, manager);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
            + " data_purpose, retention_until, updated_at) SELECT ?, '번호 12 이름 ' || g,"
            + " CASE WHEN g % 2 = 0 THEN '010-12' || lpad((g % 100)::text, 2, '0') || '-1111' END,"
            + " ?, 'test', 'test', current_date + 30, now() - (g * 7 + 3) * interval '1 second'"
            + " FROM generate_series(1, 80) g",
        office, manager);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, secondary_phone, managing_membership_id,"
            + " data_source, data_purpose, retention_until, updated_at) SELECT ?, '무관 ' || g,"
            + " '010-3456-7890', '02-12-' || g, ?, 'test', 'test', current_date + 30,"
            + " now() - (g * 11 + 5) * interval '1 second' FROM generate_series(1, 40) g",
        office,
        manager);
    return office;
  }

  @Test
  void 숫자쌍_일치가_상한을_넘으면_총건수는_상한_다음_값이고_쪽은_정확한_쪽과_같다() {
    long office = seed();
    var repository = new CustomerReadRepository(jdbcClient);
    var filter = new CustomerReadRepository.ListFilter(KEYWORD, null, false, null);
    long exactTotal =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM customer c WHERE office_id = ? AND deleted_at IS NULL AND NOT"
                + " EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id)"
                + " AND (lower(name) LIKE '%번호 12%' OR customer_phone_digit_pairs(phone) @>"
                + " ARRAY[12::smallint] OR customer_phone_digit_pairs(secondary_phone) @>"
                + " ARRAY[12::smallint])",
            Long.class, office);
    assertThat(exactTotal).isGreaterThan(BoundedCount.MAX_LIMIT);
    for (int[] window :
        new int[][] {{25, 0}, {25, 480}, {25, 1000}, {25, 1975}, {25, 3000}, {25, 9000}}) {
      var bounded = repository.findKeywordPageBounded(office, filter, window[0], window[1]);
      List<Long> expected =
          jdbcTemplate.queryForList(
              "SELECT id FROM customer c WHERE office_id = ? AND deleted_at IS NULL AND NOT EXISTS"
                  + " (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AND"
                  + " (lower(name) LIKE '%번호 12%' OR customer_phone_digit_pairs(phone) @>"
                  + " ARRAY[12::smallint] OR customer_phone_digit_pairs(secondary_phone) @>"
                  + " ARRAY[12::smallint]) ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?",
              Long.class, office, window[0], window[1]);
      assertThat(ids(bounded.rows())).as("offset=%d", window[1]).isEqualTo(expected);
      // 이 표본에는 직접 역할이나 병합 관계가 없어 OTHER도 동일한 결과여야 한다.
      var other = new CustomerReadRepository.ListFilter(KEYWORD, "OTHER", false, null);
      var otherPage = repository.findKeywordPageBounded(office, other, window[0], window[1]);
      assertThat(ids(otherPage.rows())).as("OTHER offset=%d", window[1]).isEqualTo(expected);
      if (window[1] + window[0] <= 2_000) {
        assertThat(otherPage.total()).isEqualTo(BoundedCount.MAX_LIMIT + 1);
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
