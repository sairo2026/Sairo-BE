package com.sairo.be.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

public final class DatabaseCleaner {

  private static final String TRUNCATE =
      "TRUNCATE TABLE app_user, office, operator_account, terms_catalog, rate_limit_counter,"
          + " legal_kakao_unlink_event, legal_retention_rule, deletion_queue,"
          + " price_schedule, trial_event, company_service_info, approver_profile,"
          + " billing_reconciliation_entry, system_job_run, privacy_incident, incident_log,"
          + " integration_config"
          + " RESTART IDENTITY CASCADE";

  private static final String TRUNCATE_NOTICE_STATE =
      """
      DO $notice$
      BEGIN
        IF to_regclass('public.notification_event') IS NOT NULL THEN
          TRUNCATE TABLE notification_event, notification_feed_state;
        END IF;
      END;
      $notice$
      """;

  private final JdbcTemplate jdbcTemplate;
  private final StringRedisTemplate redisTemplate;

  public DatabaseCleaner(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate) {
    this.jdbcTemplate = jdbcTemplate;
    this.redisTemplate = redisTemplate;
  }

  public void clean() {
    jdbcTemplate.execute(TRUNCATE);
    jdbcTemplate.execute(TRUNCATE_NOTICE_STATE);
    seedPropertyDefaults();
    seedInitialLaunchPromotion();
    var factory = redisTemplate.getConnectionFactory();
    if (factory != null) {
      try (var connection = factory.getConnection()) {
        connection.serverCommands().flushAll();
      }
    }
  }

  private void seedInitialLaunchPromotion() {
    jdbcTemplate.execute(
        """
        DO $seed$
        BEGIN
          IF to_regclass('public.billing_launch_promotion_policy_revision') IS NOT NULL THEN
            ALTER TABLE billing_launch_promotion_policy_revision
              DISABLE TRIGGER billing_guard_launch_promotion_policy_revision;
            INSERT INTO billing_launch_promotion_policy_revision
                (action, effective_at, joined_from, joined_through, free_months,
                 evidence_reference, proposed_at, approved_at)
            VALUES ('SCHEDULE', '2026-12-06 15:00:00+00', '2026-12-07', '2027-03-31',
                    3, 'INITIAL_RELEASE_POLICY', transaction_timestamp(), transaction_timestamp());
            ALTER TABLE billing_launch_promotion_policy_revision
              ENABLE TRIGGER billing_guard_launch_promotion_policy_revision;
          END IF;
        END;
        $seed$
        """);
  }

  private void seedPropertyDefaults() {
    try {
      Resource[] seeds =
          new PathMatchingResourcePatternResolver()
              .getResources("classpath:db/migration/V*__seed_property_default_categories.sql");
      for (Resource seed : seeds) {
        // V14는 적용 당시 전역 유일 인덱스를 사용한다. 최신 스키마에서 시스템 시드만 다시 넣는다.
        String sql = seed.getContentAsString(StandardCharsets.UTF_8);
        jdbcTemplate.execute(
            sql.replace(
                "ON CONFLICT (category_id, field_name) DO NOTHING",
                "ON CONFLICT (category_id, field_name) WHERE office_id IS NULL DO NOTHING"));
      }
    } catch (IOException e) {
      throw new IllegalStateException("기본 카테고리 시드를 읽을 수 없습니다.", e);
    }
  }
}
