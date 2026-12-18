package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class CustomerRoleRelationIntegrationTest extends CustomerIntegrationTestBase {

  @Test
  void 관계가_하나라도_남아_있는_동안만_역할_있음으로_표시하고_검증_조회는_불일치가_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long office = owner.office().getId();
    long first = createCustomer(cookie, "역할 첫째", "010-1111-0000", member);
    long second = createCustomer(cookie, "역할 둘째", "010-1111-0001", member);
    long property = createProperty(cookie, "역할 매물", categoryIdOf("APARTMENT"));
    assertThat(related(first)).isFalse();

    long ownerLink = linkOwnerOccupant(office, property, first, "OWNER", "2024-01-01");
    long occupantLink = linkOwnerOccupant(office, property, first, "OCCUPANT", "2024-01-01");
    assertThat(related(first)).isTrue();
    jdbcTemplate.update("DELETE FROM property_owner_occupant WHERE id = ?", ownerLink);
    assertThat(related(first)).isTrue();
    jdbcTemplate.update(
        "UPDATE property_owner_occupant SET customer_id = ? WHERE id = ?", second, occupantLink);
    assertThat(related(first)).isFalse();
    assertThat(related(second)).isTrue();

    Long condition =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')"
                + " RETURNING id",
            Long.class,
            first);
    assertThat(related(first)).isTrue();
    jdbcTemplate.update("DELETE FROM property_owner_occupant WHERE id = ?", occupantLink);
    assertThat(related(second)).isFalse();
    jdbcTemplate.update("DELETE FROM customer_demand_condition WHERE id = ?", condition);
    assertThat(related(first)).isFalse();

    String searchPath = "SET search_path = pg_catalog, public;";
    String verify = Files.readString(Path.of("deploy/db-runtime/verify-v101.sql")).strip();
    assertThat(verify).startsWith(searchPath);
    String verificationQuery =
        verify
            .substring(searchPath.length())
            .replace("has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')", "false")
            .replace("has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')", "false")
            .strip()
            .replaceAll(";$", "");
    var transaction =
        new TransactionTemplate(new DataSourceTransactionManager(jdbcTemplate.getDataSource()));
    Boolean verified =
        transaction.execute(
            ignored -> {
              jdbcTemplate.execute("SET LOCAL search_path = pg_catalog, public");
              return jdbcTemplate.queryForObject(verificationQuery, Boolean.class);
            });
    assertThat(verified).isTrue();
  }

  @Test
  void 같은_고객의_관계를_동시에_바꿔도_마지막에_남은_관계와_같은_값이_된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long office = owner.office().getId();
    long property = createProperty(cookie, "동시 매물", categoryIdOf("APARTMENT"));

    long both = createCustomer(cookie, "동시 둘다", "010-2222-0000", member);
    long bothDemand = demand(both);
    long bothLink = linkOwnerOccupant(office, property, both, "OWNER", "2024-01-01");
    overlap(
        "DELETE FROM property_owner_occupant WHERE id = " + bothLink,
        "DELETE FROM customer_demand_condition WHERE id = " + bothDemand);
    assertThat(related(both)).isFalse();

    long demandOnly = createCustomer(cookie, "동시 수요", "010-2222-0001", member);
    long onlyDemand = demand(demandOnly);
    overlap(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date) VALUES ("
            + office
            + ", "
            + property
            + ", "
            + demandOnly
            + ", 'OCCUPANT', DATE '2024-01-01')",
        "DELETE FROM customer_demand_condition WHERE id = " + onlyDemand);
    assertThat(related(demandOnly)).isTrue();
  }

  private void overlap(String first, String second) throws Exception {
    var dataSource = jdbcTemplate.getDataSource();
    try (var held = dataSource.getConnection();
        var later = dataSource.getConnection()) {
      held.setAutoCommit(false);
      later.setAutoCommit(false);
      try (var statement = held.createStatement()) {
        statement.execute(first);
      }
      var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
      try {
        var done =
            pool.submit(
                () -> {
                  try (var statement = later.createStatement()) {
                    statement.execute(second);
                    later.commit();
                  }
                  return null;
                });
        Thread.sleep(500);
        held.commit();
        done.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private long demand(long customerId) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')"
                + " RETURNING id",
            Long.class,
            customerId);
    return id == null ? -1 : id;
  }

  private boolean related(long customerId) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT has_role_relation FROM customer WHERE id = ?", Boolean.class, customerId));
  }
}
