package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class CustomerKeywordPrefixStageIntegrationTest extends CustomerIntegrationTestBase {

  private static final int ROWS = 4_600;
  private static final List<String> KEYWORDS = List.of("단계경계 고객", "단계경계 고객 12");
  private static final List<String> ROLES = java.util.Arrays.asList(null, "OTHER");

  @Autowired private JdbcClient jdbcClient;

  private static int nonArchived(int upTo) {
    return upTo - (upTo + 10) / 11;
  }

  private static int cutoffFor(int topMatches) {
    int cutoff = 1;
    while (nonArchived(cutoff) < topMatches) {
      cutoff++;
    }
    return cutoff;
  }

  private static List<Long> ids(List<CustomerReadRepository.ListRow> rows) {
    return rows.stream().map(CustomerReadRepository.ListRow::customerId).toList();
  }

  private long office(int topMatches) {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    int cutoff = cutoffFor(topMatches);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, updated_at, deleted_at)"
            + " SELECT ?, CASE WHEN (g <= ? AND g % 11 <> 1) OR (g > ? AND g <= 2000 AND g % 10 = 0)"
            + " OR g > 2000 OR (g <= 300 AND g % 11 = 1) THEN '단계경계 고객 12 ' || g"
            + " ELSE '무관 ' || g END, ?, 'test', 'test', current_date + 30,"
            + " now() - g * interval '1 second',"
            + " CASE WHEN g <= 600 AND g % 11 = 1 THEN now() ELSE NULL END"
            + " FROM generate_series(1, ?) g",
        office, cutoff, cutoff, manager, ROWS);
    mergeInto(office, manager, 250);
    mergeInto(office, manager, 505);
    return office;
  }

  private void mergeInto(long office, long manager, int position) {
    Long primary =
        jdbcTemplate.queryForObject(
            "SELECT id FROM customer WHERE office_id = ? AND deleted_at IS NULL"
                + " AND name IN ('무관 ' || ?, '단계경계 고객 12 ' || ?)",
            Long.class,
            office,
            position,
            position);
    for (String suffix : new String[] {"", " 둘째"}) {
      String memberName = "단계경계 고객 12 병합원본 " + position + suffix;
      jdbcTemplate.update(
          "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
              + " data_purpose, retention_until, updated_at) VALUES (?, ?, ?, 'test', 'test',"
              + " current_date + 30, now() - interval '3 days')",
          office,
          memberName,
          manager);
      long member =
          jdbcTemplate.queryForObject(
              "SELECT id FROM customer WHERE office_id = ? AND name = ?",
              Long.class,
              office,
              memberName);
      jdbcTemplate.update(
          "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
              + " executed_by_membership_id) VALUES (?, ?, ?)",
          primary,
          member,
          manager);
    }
  }

  private static final String VISIBLE_MATCH =
      " FROM customer c WHERE c.office_id = ? AND c.deleted_at IS NULL"
          + " AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id)"
          + " AND (lower(c.name) LIKE ? OR EXISTS (SELECT 1 FROM customer_merge_log l"
          + " JOIN customer m ON m.id = l.merged_customer_id"
          + " WHERE l.primary_customer_id = c.id AND lower(m.name) LIKE ?))";

  private List<Long> groundTruthIds(long office, String keyword, int size, long offset) {
    String pattern = "%" + keyword.toLowerCase() + "%";
    return jdbcTemplate.queryForList(
        "SELECT c.id" + VISIBLE_MATCH + " ORDER BY c.updated_at DESC, c.id DESC LIMIT ? OFFSET ?",
        Long.class,
        office,
        pattern,
        pattern,
        size,
        offset);
  }

  private long groundTruthTotal(long office, String keyword) {
    String pattern = "%" + keyword.toLowerCase() + "%";
    return jdbcTemplate.queryForObject(
        "SELECT count(*)" + VISIBLE_MATCH, Long.class, office, pattern, pattern);
  }

  private void verify(int topMatches, int[][] windows) {
    long office = office(topMatches);
    var repository = new CustomerReadRepository(jdbcClient);
    for (String keyword : KEYWORDS) {
      long total = groundTruthTotal(office, keyword);
      assertThat(total).as("총건수가 상한 안이어야 정확 건수를 비교할 수 있다").isBetween(2_001L, 10_000L);
      for (String role : ROLES) {
        var filter = new CustomerReadRepository.ListFilter(keyword, role, false, null);
        for (int[] window : windows) {
          int size = window[0];
          long offset = window[1];
          var bounded = repository.findKeywordPageBounded(office, filter, size, offset);
          assertThat(ids(bounded.rows()))
              .as(
                  "top=%d keyword=%s role=%s size=%d offset=%d",
                  topMatches, keyword, role, size, offset)
              .isEqualTo(groundTruthIds(office, keyword, size, offset));
          assertThat(bounded.total())
              .as("top=%d keyword=%s role=%s total", topMatches, keyword, role)
              .isEqualTo(total);
        }
      }
    }
  }

  @Test
  void 첫_단계에서_필요한_건수보다_하나_모자라면_둘째_단계로_채워도_정확한_쪽과_같다() {
    verify(24, new int[][] {{25, 0}, {25, 1}, {26, 0}});
  }

  @Test
  void 첫_단계에서_필요한_건수를_정확히_채우면_정확한_쪽과_같다() {
    verify(25, new int[][] {{25, 0}, {25, 1}, {26, 0}});
  }

  @Test
  void 첫_단계에서_필요한_건수보다_하나_많아도_정확한_쪽과_같다() {
    verify(26, new int[][] {{25, 0}, {25, 1}, {26, 0}});
  }

  @Test
  void 앞_오백행에_일치가_가득하면_쪽_위치에_따라_첫_단계_또는_둘째_단계로_채워도_같다() {
    verify(455, new int[][] {{25, 400}, {25, 430}, {25, 450}, {25, 475}, {25, 480}, {25, 500}});
  }

  @Test
  void 필요한_건수가_오백행을_넘으면_첫_단계를_건너뛰고_예산_끝에서도_같다() {
    verify(0, new int[][] {{25, 480}, {25, 500}, {25, 1000}, {25, 1950}, {25, 1975}, {25, 1976}});
  }
}
