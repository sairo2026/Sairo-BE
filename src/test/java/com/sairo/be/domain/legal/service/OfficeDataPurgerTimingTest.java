package com.sairo.be.domain.legal.service;

import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OfficeDataPurgerTimingTest extends VisitOutcomeTestBase {

  private static final List<String> RESULTS = new ArrayList<>();

  @Autowired private OfficeDataPurger purger;

  private void seed(long officeId, long membershipId, int count) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '고객 ' || g, ?, 'test', 'test', current_date + 30"
            + " FROM generate_series(1, ?) g",
        officeId,
        membershipId,
        count);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min, price_max)"
            + " SELECT id, 'SALE', 1, 2 FROM customer WHERE office_id = ? AND name LIKE '고객 %'",
        officeId);
  }

  private long millis(Runnable work) {
    long start = System.nanoTime();
    work.run();
    return (System.nanoTime() - start) / 1_000_000;
  }

  private void withoutBundle() {
    jdbcTemplate.execute("DROP INDEX IF EXISTS ix_customer_demand_condition_office_recent");
    jdbcTemplate.execute("DROP INDEX IF EXISTS ix_customer_demand_region_condition");
    jdbcTemplate.execute(
        "DROP TRIGGER IF EXISTS customer_demand_condition_office ON customer_demand_condition");
    jdbcTemplate.execute(
        "DROP TRIGGER IF EXISTS customer_demand_condition_deleted_role_relation"
            + " ON customer_demand_condition");
    jdbcTemplate.execute(
        """
        CREATE OR REPLACE FUNCTION public.sairo_sync_customer_role_relation(p_customer bigint)
        RETURNS void LANGUAGE plpgsql SECURITY DEFINER
        SET search_path = pg_catalog, pg_temp
        AS $$
        BEGIN
            PERFORM 1 FROM public.customer WHERE id = p_customer FOR NO KEY UPDATE;
            UPDATE public.customer c
            SET has_role_relation = r.related
            FROM (
                SELECT EXISTS (
                           SELECT FROM public.customer_demand_condition d
                           WHERE d.customer_id = p_customer)
                       OR EXISTS (
                           SELECT FROM public.property_owner_occupant o
                           WHERE o.customer_id = p_customer)
                       AS related
            ) r
            WHERE c.id = p_customer AND c.has_role_relation IS DISTINCT FROM r.related;
        END;
        $$
        """);
  }

  private Map<String, Double> work() throws InterruptedException {
    jdbcTemplate.queryForList("SELECT pg_stat_force_next_flush()");
    Thread.sleep(1_500);
    Map<String, Double> values = new HashMap<>();
    jdbcTemplate.query(
        "SELECT 'rows ' || relname AS name, seq_tup_read::float8 AS value"
            + " FROM pg_stat_user_tables UNION ALL"
            + " SELECT 'ms ' || funcname, total_time FROM pg_stat_user_functions",
        rs -> {
          values.merge(rs.getString("name"), rs.getDouble("value"), Double::sum);
        });
    return values;
  }

  private static String top(Map<String, Double> before, Map<String, Double> after, String kind) {
    return after.entrySet().stream()
        .filter(entry -> entry.getKey().startsWith(kind))
        .map(
            entry ->
                Map.entry(
                    entry.getKey(), entry.getValue() - before.getOrDefault(entry.getKey(), 0.0)))
        .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
        .limit(4)
        .map(entry -> entry.getKey().substring(kind.length()) + "=" + Math.round(entry.getValue()))
        .collect(Collectors.joining(","));
  }

  @ParameterizedTest
  @Order(1)
  @CsvSource({
    "true,natural",
    "true,natural",
    "true,natural",
    "true,analyzed",
    "true,stale",
    "false,natural",
    "false,natural",
    "false,natural",
    "false,analyzed",
    "false,stale"
  })
  void measure(boolean bundle, String mode) throws Exception {
    jdbcTemplate.execute("ALTER SYSTEM SET track_functions = 'all'");
    jdbcTemplate.queryForList("SELECT pg_reload_conf()");
    if (!bundle) {
      withoutBundle();
    }
    boolean stale = "stale".equals(mode);
    for (String table : List.of("customer", "customer_demand_condition")) {
      jdbcTemplate.execute("ALTER TABLE " + table + " SET (autovacuum_enabled = " + !stale + ")");
    }
    var small = confirmed();
    var large = confirmed();
    if (stale) {
      var tiny = confirmed();
      seed(tiny.base().owner().office().getId(), tiny.base().owner().membership().getId(), 3);
      jdbcTemplate.execute("ANALYZE");
      for (int i = 0; i < 8; i++) {
        purger.execute(tiny.base().owner().office().getId(), Instant.now());
        seed(tiny.base().owner().office().getId(), tiny.base().owner().membership().getId(), 3);
      }
    }
    long seeding =
        millis(
            () -> {
              seed(
                  small.base().owner().office().getId(),
                  small.base().owner().membership().getId(),
                  4_000);
              seed(
                  large.base().owner().office().getId(),
                  large.base().owner().membership().getId(),
                  8_000);
            });
    if ("analyzed".equals(mode)) {
      jdbcTemplate.execute("ANALYZE");
    }
    long first = millis(() -> purger.execute(small.base().owner().office().getId(), Instant.now()));
    var before = work();
    long second =
        millis(() -> purger.execute(large.base().owner().office().getId(), Instant.now()));
    var after = work();
    RESULTS.add(
        "bundle=%s %s seed=%d small=%d large=%d seq[%s] fn[%s]"
            .formatted(
                bundle,
                mode,
                seeding,
                first,
                second,
                top(before, after, "rows "),
                top(before, after, "ms ")));
  }

  @Test
  @Order(2)
  void report() {
    throw new AssertionError("\n" + String.join("\n", RESULTS));
  }
}
