package com.sairo.be.domain.legal.seed;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.DatabaseCleaner;
import com.sairo.be.support.IntegrationTest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

@IntegrationTest
class TermsCatalogLaunchEffectiveMigrationTest {

  private static final String SEED =
      "db/migration/V15__seed_terms_catalog_and_legal_retention_rules.sql";
  private static final String TOS_PRIVACY =
      "db/migration/V30__add_terms_catalog_tos_privacy_1_1.sql";
  private static final String SUBSCRIPTION =
      "db/migration/V31__add_terms_catalog_subscription_purchase_1_1.sql";
  private static final String LAUNCH_EFFECTIVE =
      "db/migration/V40__move_terms_1_1_effective_to_launch.sql";
  private static final Instant IMMEDIATE_EFFECTIVE = Instant.parse("2026-11-30T15:00:00Z");

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private StringRedisTemplate redisTemplate;

  @BeforeEach
  void 시드와_앞선_1_1_행을_적용한다() throws Exception {
    new DatabaseCleaner(jdbcTemplate, redisTemplate).clean();
    run(SEED);
    run(TOS_PRIVACY);
    run(SUBSCRIPTION);
  }

  private void run(String path) throws Exception {
    jdbcTemplate.execute(new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
  }

  private Map<String, Instant> effectiveAts() {
    List<Map<String, Object>> rows =
        jdbcTemplate.queryForList(
            "SELECT terms_code, terms_version, effective_at FROM terms_catalog");
    return rows.stream()
        .collect(
            java.util.stream.Collectors.toMap(
                r -> r.get("terms_code") + ":" + r.get("terms_version"),
                r -> ((java.sql.Timestamp) r.get("effective_at")).toInstant()));
  }

  @Test
  void 세_1_1_행의_시행_시각이_2026년_12월_1일_0시로_바뀌고_다른_행은_그대로다() throws Exception {
    Map<String, Instant> before = effectiveAts();

    run(LAUNCH_EFFECTIVE);

    Map<String, Instant> after = effectiveAts();
    assertThat(after.keySet()).isEqualTo(before.keySet());
    for (String key : List.of("TOS:1.1", "PRIVACY:1.1", "SUBSCRIPTION_PURCHASE:1.1")) {
      assertThat(before.get(key)).isNotEqualTo(IMMEDIATE_EFFECTIVE);
      assertThat(after.get(key)).isEqualTo(IMMEDIATE_EFFECTIVE);
    }
    after.keySet().stream()
        .filter(key -> !key.endsWith(":1.1"))
        .forEach(key -> assertThat(after.get(key)).isEqualTo(before.get(key)));
  }

  @Test
  void 두_번_적용해도_결과가_같다() throws Exception {
    run(LAUNCH_EFFECTIVE);
    Map<String, Instant> once = effectiveAts();

    run(LAUNCH_EFFECTIVE);

    assertThat(effectiveAts()).isEqualTo(once);
  }
}
