package com.sairo.be.perf;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class GenericPlanProbeIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private PlatformTransactionManager transactions;
  @Autowired private CustomerReadRepository customers;
  @Autowired private com.sairo.be.domain.property.repository.PropertyReadRepository properties;

  @Test
  void 공용_계획이_사무소를_가리지_않는_색인을_읽는지_적는다() {
    TestData.Staff mine = newStaff(OfficeMembershipRole.OWNER);
    List<TestData.Staff> others =
        List.of(newStaff(OfficeMembershipRole.OWNER), newStaff(OfficeMembershipRole.OWNER));
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              fill(mine);
              for (TestData.Staff other : others) {
                fill(other);
                for (String mode : List.of("force_custom_plan", "force_generic_plan")) {
                  jdbcTemplate.execute("SET LOCAL plan_cache_mode = '" + mode + "'");
                  measure(
                      mode + " 고객 중복 확인",
                      () -> customers.findDuplicates(office(mine), "김고객7", "010-7000-0007"));
                  measure(
                      mode + " 매물 주소 조회",
                      () ->
                          properties.findDuplicates(
                              office(mine), "합성시 시험구 견본로 7", "7호", null, true));
                  measure(
                      mode + " 희망 조건 매물",
                      () ->
                          customers.findCandidateProperties(
                              office(mine),
                              new CustomerReadRepository.ConditionRow(
                                  1, 1, "SALE", null, null, null, null, null, null, null, null,
                                  null, null, null, null, null),
                              List.of("견본로 7")));
                }
              }
            });
  }

  private static long office(TestData.Staff staff) {
    return staff.office().getId();
  }

  private void measure(String name, Runnable query) {
    List<Long> before = reads();
    long started = System.nanoTime();
    query.run();
    long micros = (System.nanoTime() - started) / 1_000;
    List<Long> after = reads();
    print(
        "%s: %d us, 글자 색인 %d회 %d항목, 고객 %d줄, 매물 %d줄"
            .formatted(
                name,
                micros,
                after.get(0) - before.get(0),
                after.get(1) - before.get(1),
                after.get(2) - before.get(2),
                after.get(3) - before.get(3)));
  }

  private List<Long> reads() {
    return jdbcTemplate.queryForObject(
        "SELECT coalesce(sum(pg_stat_get_xact_numscans(i.indexrelid)), 0),"
            + " coalesce(sum(pg_stat_get_xact_tuples_returned(i.indexrelid)), 0),"
            + " (SELECT seq_tup_read + idx_tup_fetch FROM pg_stat_xact_user_tables"
            + " WHERE relname = 'customer'),"
            + " (SELECT seq_tup_read + idx_tup_fetch FROM pg_stat_xact_user_tables"
            + " WHERE relname = 'property')"
            + " FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid"
            + " WHERE i.indrelid IN ('customer'::regclass, 'property'::regclass)"
            + " AND c.relname LIKE '%trgm'",
        (rs, row) -> List.of(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
  }

  private void fill(TestData.Staff staff) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, phone, managing_membership_id, data_source,"
            + " data_purpose, retention_until) SELECT ?, '김고객' || g % 100,"
            + " '010-7000-' || lpad(g::text, 4, '0'), ?, 'test', 'test', current_date + 30"
            + " FROM generate_series(1, 9999) g",
        office(staff), staff.membership().getId());
    jdbcTemplate.update(
        """
        WITH created AS (
          INSERT INTO property (office_id, category_id, name, address, address_detail,
                                occupancy_status, managing_membership_id, registration_stage)
          SELECT ?, ?, '합성매물 ' || g, '합성시 시험구 견본로 ' || g / 200, g % 200 || '호',
                 'VACANT', ?, 'ACTIVE'
          FROM generate_series(1, 10000) g RETURNING id
        )
        INSERT INTO property_offer (property_id, deal_type, status, sale_price)
        SELECT id, 'SALE', 'AVAILABLE', 100000000 FROM created
        """,
        office(staff), categoryIdOf("APARTMENT"), staff.membership().getId());
    jdbcTemplate.queryForList(
        "SELECT gin_clean_pending_list(i.indexrelid) FROM pg_index i"
            + " JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_am a ON a.oid = c.relam"
            + " WHERE a.amname = 'gin'"
            + " AND i.indrelid IN ('customer'::regclass, 'property'::regclass)");
    jdbcTemplate.execute("ANALYZE customer");
    jdbcTemplate.execute("ANALYZE property");
    jdbcTemplate.execute("ANALYZE property_offer");
  }

  private static void print(String line) {
    try {
      Files.writeString(
          Path.of("build/generic.txt"),
          line + "\n",
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (java.io.IOException exception) {
      throw new java.io.UncheckedIOException(exception);
    }
  }
}
