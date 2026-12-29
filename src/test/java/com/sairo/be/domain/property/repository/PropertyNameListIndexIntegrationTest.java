package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PropertyNameListIndexIntegrationTest extends PropertyIntegrationTestBase {

  private static final String INDEX_COUNT =
      "SELECT count(*) FROM pg_index WHERE indisvalid AND indexrelid IN"
          + " (to_regclass('public.ix_property_office_name_active'),"
          + " to_regclass('public.ix_property_office_name_archived'))";

  @Autowired private PlatformTransactionManager transactions;

  private static String migration() throws IOException {
    return new ClassPathResource("db/migration/V140__index_property_name_list.sql")
        .getContentAsString(StandardCharsets.UTF_8);
  }

  private void rolledBack(Runnable work) {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              work.run();
            });
  }

  private long indexes() {
    return jdbcTemplate.queryForObject(INDEX_COUNT, Long.class);
  }

  private String plan(String sql, Object... args) {
    return String.join(
        "\n", jdbcTemplate.queryForList("EXPLAIN (COSTS OFF) " + sql, String.class, args));
  }

  @Test
  void 이름순_첫_쪽과_다음_쪽과_마지막_쪽은_사무소_이름_색인에서_바로_읽는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    rolledBack(
        () -> {
          jdbcTemplate.update(
              """
              INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                                    managing_membership_id, registration_stage, deleted_at)
              SELECT ?, ?, '매물 ' || lpad((g / 3)::text, 6, '0'), '서울시', 'VACANT', ?, 'ACTIVE',
                     CASE WHEN g % 10 = 0 THEN now() END
              FROM generate_series(1, 6000) g
              """,
              office, categoryIdOf("APARTMENT"), owner.membership().getId());
          jdbcTemplate.execute("ANALYZE property");
          for (String scope : List.of("IS NULL", "IS NOT NULL")) {
            String index =
                scope.equals("IS NULL")
                    ? "ix_property_office_name_active"
                    : "ix_property_office_name_archived";
            String from = "SELECT p.id FROM property p WHERE p.office_id = ? AND p.deleted_at ";
            assertThat(plan(from + scope + " ORDER BY p.name ASC, p.id DESC LIMIT 51", office))
                .contains(index)
                .doesNotContain("Sort");
            assertThat(plan(from + scope + " ORDER BY p.name DESC, p.id ASC LIMIT 51", office))
                .contains(index)
                .doesNotContain("Sort");
            assertThat(plan(from + scope + " ORDER BY p.name DESC, p.id DESC LIMIT 51", office))
                .contains(index)
                .contains("Presorted Key: name");
            assertThat(
                    plan(
                        from
                            + scope
                            + " AND (p.name, ?::bigint) > (?, p.id)"
                            + " ORDER BY p.name ASC, p.id DESC LIMIT 51",
                        office,
                        100L,
                        "매물 001000"))
                .contains(index)
                .containsPattern("Index Cond: .*name")
                .doesNotContain("Sort");
          }
        });
  }

  @Test
  void 이름_색인_마이그레이션은_유효하면_건너뛰고_미루면_만들지_않고_다른_정의는_거부한다() throws IOException {
    String sql = migration();
    assertThat(sql).doesNotContain("CONCURRENTLY");
    assertThat(indexes()).isEqualTo(2);
    rolledBack(
        () -> {
          jdbcTemplate.execute(sql);
          assertThat(indexes()).isEqualTo(2);
          jdbcTemplate.execute(
              "DROP INDEX ix_property_office_name_active, ix_property_office_name_archived");
          jdbcTemplate.execute("SET LOCAL sairo.defer_customer_phone_pair_backfill = 'on'");
          jdbcTemplate.execute(sql);
          assertThat(indexes()).isZero();
          jdbcTemplate.execute("SET LOCAL sairo.defer_customer_phone_pair_backfill = 'off'");
          jdbcTemplate.execute(sql);
          assertThat(indexes()).isEqualTo(2);
        });
    rolledBack(
        () -> {
          jdbcTemplate.execute("DROP INDEX ix_property_office_name_active");
          jdbcTemplate.execute(
              "CREATE INDEX ix_property_office_name_active ON property (office_id, name)");
          assertThatThrownBy(() -> jdbcTemplate.execute(sql))
              .hasMessageContaining("ix_property_office_name_active is invalid");
        });
    assertThat(indexes()).isEqualTo(2);
  }
}
