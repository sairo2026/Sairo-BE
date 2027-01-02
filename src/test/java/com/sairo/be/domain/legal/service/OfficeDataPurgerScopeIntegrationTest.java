package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
class OfficeDataPurgerScopeIntegrationTest extends VisitOutcomeTestBase {

  private static final Set<String> SUMMARY =
      Set.of(
          "customer_summary_count",
          "customer_summary_delta",
          "task_view_count",
          "task_view_delta",
          "visit_coordination_status_count");
  private static final String NOTHING = "DELETE FROM deletion_pending_object WHERE false";

  @Autowired private OfficeDataPurger purger;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private DeletionObjectCleanup cleanup;
  @Autowired private InMemoryObjectStorage storage;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private PostgreSQLContainer postgres;

  private SelectionFixture target;
  private SelectionFixture neighbour;
  private long office;
  private long other;

  @BeforeEach
  void seed() throws Exception {
    target = confirmed();
    neighbour = confirmed();
    office = target.base().owner().office().getId();
    other = neighbour.base().owner().office().getId();
    seedCustomers(jdbcTemplate, target, 40);
    seedCustomers(jdbcTemplate, neighbour, 40);
    for (SelectionFixture each : List.of(target, neighbour)) {
      jdbcTemplate.update(
          "INSERT INTO property_photo (property_id, object_key, sort_order) VALUES (?, ?, 1)",
          each.base().propertyId(),
          "photos/" + each.base().propertyId());
    }
  }

  private static void seedCustomers(JdbcTemplate jdbc, SelectionFixture fixture, int customers) {
    long officeId = fixture.base().owner().office().getId();
    jdbc.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '고객 ' || g, ?, 'test', 'test', current_date + 30"
            + " FROM generate_series(1, ?) g",
        officeId,
        fixture.base().owner().membership().getId(),
        customers);
    jdbc.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min, price_max)"
            + " SELECT c.id, 'SALE', 1, 2 FROM customer c WHERE c.office_id = ?"
            + " AND c.name LIKE '고객 %' AND NOT EXISTS (SELECT FROM customer_demand_condition d"
            + " WHERE d.customer_id = c.id)",
        officeId);
  }

  private long contract(SelectionFixture fixture) {
    long membership = fixture.base().owner().membership().getId();
    long contract =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id)"
                + " VALUES (?, ?, 'SALE', ?) RETURNING id",
            Long.class,
            fixture.base().owner().office().getId(),
            fixture.base().propertyId(),
            membership);
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, customer_id)"
            + " VALUES (?, 'BUYER_TENANT', 1, '당사자', ?)",
        contract,
        fixture.base().customer());
    long revision =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract_revision (contract_id, revision_no, revision_type,"
                + " current_snapshot, effective_at, recorded_by_membership_id)"
                + " VALUES (?, 1, 'SIGNED', '{}', now(), ?) RETURNING id",
            Long.class,
            contract,
            membership);
    jdbcTemplate.update(
        "INSERT INTO contract_document (contract_id, contract_revision_id, document_type,"
            + " version_no, written_date, delivered_date, retention_end_date, retention_years,"
            + " object_key, uploaded_by_membership_id)"
            + " SELECT ?, ?, 'SALES_CONTRACT', n, current_date - 3000, current_date - 3000,"
            + " current_date + days, 5, 'contracts/' || ? || '/' || n, ?"
            + " FROM (VALUES (1, -10), (2, 10)) v(n, days)",
        contract,
        revision,
        contract,
        membership);
    return contract;
  }

  private OfficeDataPurger withSql(UnaryOperator<String> change) {
    var client =
        (JdbcClient)
            Proxy.newProxyInstance(
                JdbcClient.class.getClassLoader(),
                new Class<?>[] {JdbcClient.class},
                (proxy, method, args) -> {
                  Object[] used =
                      "sql".equals(method.getName())
                          ? new Object[] {change.apply((String) args[0])}
                          : args;
                  try {
                    return method.invoke(jdbcClient, used);
                  } catch (InvocationTargetException e) {
                    throw e.getCause();
                  }
                });
    return new OfficeDataPurger(client, cleanup);
  }

  private List<String> tables() {
    return jdbcTemplate.queryForList(
        "SELECT c.relname FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace"
            + " AND c.relkind = 'r' ORDER BY 1",
        String.class);
  }

  private String digest(String table, String where) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) || ' ' || coalesce(md5(string_agg(h, '' ORDER BY h)), '')"
            + " FROM (SELECT md5(t::text) AS h FROM "
            + table
            + " t WHERE "
            + where
            + ") r",
        String.class);
  }

  private Map<String, String> snapshot() {
    Map<String, String> digests = new TreeMap<>();
    for (String table : tables()) {
      if (!SUMMARY.contains(table)) {
        digests.put(table, digest(table, "true"));
      }
    }
    digests.put("customer summary", summary("true"));
    digests.put("coordination summary", digest("visit_coordination_status_count", "true"));
    return digests;
  }

  private String summary(String where) {
    return jdbcTemplate.queryForObject(
        "SELECT coalesce(string_agg(s.office_id || ':' || s.active || ':' || s.none, ','"
            + " ORDER BY s.office_id), '') FROM (SELECT office_id, sum(active_count) AS active,"
            + " sum(no_relation_count) AS none FROM (SELECT office_id, active_count,"
            + " no_relation_count FROM customer_summary_count UNION ALL SELECT office_id,"
            + " active_delta, no_relation_delta FROM customer_summary_delta) x WHERE "
            + where
            + " GROUP BY office_id) s WHERE s.active <> 0 OR s.none <> 0",
        String.class);
  }

  private String owned(OfficeDataPurger.Step step) {
    return "("
        + step.where().replaceAll(":today\\b", "current_date").replaceAll(":o\\b", "" + office)
        + ")";
  }

  private Map<String, String> neighbourRows(boolean targetGone) {
    Map<String, String> digests = new TreeMap<>();
    Map<String, OfficeDataPurger.Step> steps =
        OfficeDataPurger.STEPS.stream()
            .collect(Collectors.toMap(OfficeDataPurger.Step::table, step -> step));
    Set<String> withOffice = tablesWithOffice();
    for (String table : tables()) {
      if (SUMMARY.contains(table) || table.equals("deletion_pending_object")) {
        continue;
      }
      if (steps.containsKey(table)) {
        String where = targetGone ? "true" : owned(steps.get(table)) + " IS NOT TRUE";
        digests.put(table, digest(table, where));
      } else if (withOffice.contains(table)) {
        digests.put(table, digest(table, "office_id IS DISTINCT FROM " + office));
      } else {
        digests.put(table, digest(table, "true"));
      }
    }
    digests.put("customer summary", summary("office_id <> " + office));
    digests.put(
        "coordination summary",
        digest("visit_coordination_status_count", "office_id <> " + office));
    return digests;
  }

  private Set<String> tablesWithOffice() {
    return Set.copyOf(
        jdbcTemplate.queryForList(
            "SELECT c.relname FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid"
                + " WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'"
                + " AND a.attname = 'office_id' AND NOT a.attisdropped",
            String.class));
  }

  private Map<String, String> remaining() {
    Map<String, String> digests = new TreeMap<>();
    Set<String> purged =
        OfficeDataPurger.STEPS.stream()
            .map(OfficeDataPurger.Step::table)
            .collect(Collectors.toSet());
    for (String table : tablesWithOffice()) {
      if (!purged.contains(table) && !SUMMARY.contains(table)) {
        digests.put(table, digest(table, "office_id = " + office));
      }
    }
    return digests;
  }

  @Test
  void 계획을_새로_세우기_전과_후의_파기는_모든_표에_같은_행을_남긴다() {
    long contract = contract(target);
    contract(neighbour);
    AtomicInteger skipped = new AtomicInteger();
    OfficeDataPurger earlier =
        withSql(
            sql -> {
              if (!sql.equals(OfficeDataPurger.FRESH_PLANS)) {
                return sql;
              }
              skipped.incrementAndGet();
              return NOTHING;
            });
    Instant now = Instant.now();
    String kept = digest("contract", "id = " + contract);
    String party = digest("contract_party", "contract_id = " + contract);
    String document = digest("contract_document", "retention_end_date >= current_date");

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              Map<String, String> untouched = snapshot();
              jdbcTemplate.execute("SAVEPOINT before_purge");
              long earlierRows = earlier.execute(office, now);
              Map<String, String> expected = snapshot();
              jdbcTemplate.execute("ROLLBACK TO SAVEPOINT before_purge");
              assertThat(snapshot()).isEqualTo(untouched).isNotEqualTo(expected);

              assertThat(purger.execute(office, now)).isEqualTo(earlierRows).isPositive();

              assertThat(snapshot()).isEqualTo(expected);
            });

    assertThat(skipped).hasValue(1);
    assertThat(digest("contract", "id = " + contract)).isEqualTo(kept);
    assertThat(digest("contract_party", "contract_id = " + contract)).isEqualTo(party);
    assertThat(digest("contract_document", "retention_end_date >= current_date"))
        .isEqualTo(document)
        .startsWith("2 ");
    assertThat(
            count(
                "SELECT count(*) FROM contract_document WHERE contract_id = ?"
                    + " AND retention_end_date < current_date",
                contract))
        .isZero();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id FROM customer WHERE office_id = ?", Long.class, office))
        .containsExactly(target.base().customer());
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id FROM property WHERE office_id = ?", Long.class, office))
        .containsExactly(target.base().propertyId());
  }

  @Test
  void 대상_사무소의_업무_표는_모두_비고_다른_사무소의_모든_행은_그대로다() {
    Map<String, String> neighbours = neighbourRows(false);
    Map<String, String> held = remaining();

    purger.execute(office, Instant.now());

    for (OfficeDataPurger.Step step : OfficeDataPurger.STEPS) {
      assertThat(count("SELECT count(*) FROM " + step.table() + " WHERE " + owned(step)))
          .as(step.table())
          .isZero();
    }
    assertThat(neighbourRows(true)).isEqualTo(neighbours);
    assertThat(summary("office_id = " + office)).isEmpty();
    assertThat(digest("visit_coordination_status_count", "office_id = " + office)).startsWith("0 ");
    remaining()
        .forEach(
            (table, digest) -> {
              if (!digest.startsWith("0 ")) {
                assertThat(digest).as(table).isEqualTo(held.get(table));
              }
            });
  }

  @Test
  void 마지막_표를_지우다_실패하면_모든_표가_파기_전과_같다() {
    Map<String, String> before = snapshot();
    AtomicInteger failures = new AtomicInteger();
    OfficeDataPurger failing =
        withSql(
            sql -> {
              if (sql.startsWith("DELETE FROM customer WHERE")) {
                failures.incrementAndGet();
                assertThat(count("SELECT count(*) FROM property WHERE office_id = ?", office))
                    .isZero();
                throw new IllegalStateException("파기 도중 의도한 실패");
              }
              return sql;
            });

    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> failing.execute(office, Instant.now())))
        .isInstanceOf(IllegalStateException.class);

    assertThat(failures).hasValue(1);
    assertThat(snapshot()).isEqualTo(before);
  }

  @Test
  void 파기가_끝나기_전에도_다른_사무소는_기다리지_않고_등록하고_고치고_지운다() {
    seedCustomers(jdbcTemplate, target, 2_500);
    var independent = new TransactionTemplate(transactionManager);
    independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              purger.execute(office, Instant.now());
              assertThat(
                      jdbcTemplate.queryForList(
                          "SELECT DISTINCT l.mode FROM pg_locks l WHERE l.pid = pg_backend_pid()"
                              + " AND l.locktype = 'relation'",
                          String.class))
                  .isSubsetOf("AccessShareLock", "RowShareLock", "RowExclusiveLock");
              assertThat(
                      count(
                          "SELECT count(*) FROM pg_locks l WHERE l.pid = pg_backend_pid()"
                              + " AND l.locktype = 'advisory'"))
                  .isPositive();

              independent.executeWithoutResult(
                  inner -> {
                    jdbcTemplate.execute("SET LOCAL lock_timeout = '2s'");
                    seedCustomers(jdbcTemplate, neighbour, 2_500);
                    jdbcTemplate.update(
                        "UPDATE customer SET deleted_at = now() WHERE office_id = ?"
                            + " AND name = '고객 1'",
                        other);
                    jdbcTemplate.update(
                        "DELETE FROM customer_demand_condition WHERE customer_id IN"
                            + " (SELECT id FROM customer WHERE office_id = ? AND name = '고객 2')",
                        other);
                    jdbcTemplate.update(
                        "UPDATE property SET updated_at = now() WHERE office_id = ?", other);
                    jdbcTemplate.update(
                        "UPDATE visit_coordination SET updated_at = now() WHERE office_id = ?",
                        other);
                    jdbcTemplate.update(
                        "DELETE FROM property_photo WHERE property_id = ?",
                        neighbour.base().propertyId());
                  });
            });

    jdbcTemplate.execute("SELECT sairo_customer_summary_compact(true)");
    assertThat(summary("office_id = " + office)).isEmpty();
    assertThat(summary("office_id = " + other))
        .isEqualTo(
            jdbcTemplate.queryForObject(
                "SELECT office_id || ':' || count(*) FILTER (WHERE deleted_at IS NULL) || ':'"
                    + " || count(*) FILTER (WHERE deleted_at IS NULL AND NOT has_role_relation)"
                    + " FROM customer WHERE office_id = ? GROUP BY office_id",
                String.class,
                other));
  }

  @Test
  void 표가_작을_때_세운_계획이_남은_연결로도_고객_표를_행마다_훑지_않는다() {
    int customers = 2_000;
    var source =
        new SingleConnectionDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword(), true);
    try {
      var jdbc = new JdbcTemplate(source);
      var client = JdbcClient.create(jdbc);
      var pooled = new OfficeDataPurger(client, new DeletionObjectCleanup(client, storage));
      var single = new TransactionTemplate(new DataSourceTransactionManager(source));
      for (int i = 0; i < 8; i++) {
        single.executeWithoutResult(status -> pooled.execute(other, Instant.now()));
        seedCustomers(jdbcTemplate, neighbour, 3);
      }
      seedCustomers(jdbcTemplate, target, customers);
      long before = scannedCustomers(jdbc);

      single.executeWithoutResult(status -> pooled.execute(office, Instant.now()));

      assertThat(scannedCustomers(jdbc) - before).isLessThan(20L * customers);
      assertThat(count("SELECT count(*) FROM customer WHERE office_id = ?", office)).isZero();
    } finally {
      source.destroy();
    }
  }

  private static long scannedCustomers(JdbcTemplate jdbc) {
    jdbc.queryForList("SELECT pg_stat_force_next_flush()");
    jdbc.execute("SELECT 1");
    return jdbc.queryForObject(
        "SELECT seq_tup_read FROM pg_stat_user_tables WHERE relname = 'customer'", Long.class);
  }
}
