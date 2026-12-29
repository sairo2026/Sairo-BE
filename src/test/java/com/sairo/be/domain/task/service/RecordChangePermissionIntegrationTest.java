package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sairo.be.domain.customer.service.CustomerCommandService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.sql.SQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class RecordChangePermissionIntegrationTest extends CustomerIntegrationTestBase {

  private static final String ROLE = "record_change_member_test";

  @Autowired private CustomerCommandService customers;
  @Autowired private PropertyCommandService properties;
  @Autowired private PlatformTransactionManager transactions;

  private StaffPrincipal principal;
  private long customer;
  private long property;

  @BeforeEach
  void records() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long member = owner.membership().getId();
    principal = owner.principal();
    customer = createCustomer(cookie, "권한 고객", "010-1111-2222", member);
    property = createProperty(cookie, "권한 매물", categoryIdOf("APARTMENT"));
  }

  private static JsonNode body(String json) {
    return JsonMapper.builder().build().readTree(json);
  }

  private void asMemberRole(boolean granted, Runnable work) {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("CREATE ROLE " + ROLE + " NOLOGIN");
              jdbcTemplate.execute("GRANT USAGE ON SCHEMA public TO " + ROLE);
              jdbcTemplate.execute("GRANT ALL ON ALL TABLES IN SCHEMA public TO " + ROLE);
              jdbcTemplate.execute("GRANT ALL ON ALL SEQUENCES IN SCHEMA public TO " + ROLE);
              jdbcTemplate.execute("REVOKE ALL ON record_change_event FROM " + ROLE);
              jdbcTemplate.execute(
                  "REVOKE ALL ON SEQUENCE record_change_event_id_seq FROM " + ROLE);
              if (granted) {
                jdbcTemplate.execute("GRANT SELECT, INSERT ON record_change_event TO " + ROLE);
                jdbcTemplate.execute(
                    "GRANT USAGE ON SEQUENCE record_change_event_id_seq TO " + ROLE);
              }
              jdbcTemplate.execute("SET LOCAL ROLE " + ROLE);
              work.run();
            });
  }

  private void editCustomer() {
    customers.update(principal, customer, customerVersion(customer), body("{\"name\":\"새 이름\"}"));
  }

  private void editProperty() {
    properties.update(principal, property, propertyVersion(property), body("{\"memo\":\"새 메모\"}"));
  }

  private void deleteCustomer() {
    customers.delete(principal, customer, customerVersion(customer));
  }

  private void denied(Runnable work) {
    Throwable failure = catchThrowable(() -> asMemberRole(false, work));
    assertThat(failure).isNotNull();
    Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
    assertThat(cause).isInstanceOf(SQLException.class);
    assertThat(((SQLException) cause).getSQLState()).isEqualTo("42501");
    assertThat(cause.getMessage()).contains("record_change_event");
  }

  private long count(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  @Test
  void 이력_표_권한이_없는_역할은_수정이_실패하고_아무것도_바뀌지_않는다() {
    denied(this::editCustomer);
    denied(this::editProperty);

    assertThat(count("SELECT count(*) FROM customer WHERE id = ? AND name = '권한 고객'", customer))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM property WHERE id = ? AND memo IS NULL", property))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM record_change_event")).isZero();
  }

  @Test
  void 이력_표_권한이_없는_역할도_고객을_삭제할_수_있다() {
    asMemberRole(
        false,
        () -> {
          deleteCustomer();
          assertThat(count("SELECT count(*) FROM customer WHERE id = ?", customer)).isZero();
        });
  }

  @Test
  void 읽기와_추가_권한만_받은_역할은_수정하고_이력을_남기고_삭제하면_함께_지운다() {
    asMemberRole(
        true,
        () -> {
          editCustomer();
          editProperty();
          assertThat(count("SELECT count(*) FROM record_change_event")).isEqualTo(2);
          deleteCustomer();
          assertThat(count("SELECT count(*) FROM customer WHERE id = ?", customer)).isZero();
          assertThat(count("SELECT count(*) FROM record_change_event")).isEqualTo(1);
        });
  }
}
