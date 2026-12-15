package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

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

    String verify = Files.readString(Path.of("deploy/db-runtime/verify-v101.sql"));
    assertThat(
            jdbcTemplate.queryForObject(
                verify
                    .replace(
                        "has_function_privilege('sairo_member_runtime', p.oid, 'EXECUTE')", "false")
                    .replace(
                        "has_function_privilege('sairo_operator_runtime', p.oid, 'EXECUTE')",
                        "false")
                    .strip()
                    .replaceAll(";$", ""),
                Boolean.class))
        .isTrue();
  }

  private boolean related(long customerId) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT has_role_relation FROM customer WHERE id = ?", Boolean.class, customerId));
  }
}
