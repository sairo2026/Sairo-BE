package com.sairo.be.domain.task.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.MemberNoticeJob;
import com.sairo.be.global.support.MemberNoticeWorker;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
@TestPropertySource(properties = {"sairo.work.handoff-enabled=true", "sairo.batch.enabled=false"})
class WorkDelegationRuntimeRoleIntegrationTest extends CustomerIntegrationTestBase {

  private static final int MIGRATION = 189;

  @Autowired private List<MemberNoticeJob> jobs;
  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private Clock clock;

  @Value("${sairo.batch.enabled}")
  private boolean batchEnabled;

  private DeployedRoles roles;
  private TestData.Staff owner;
  private TestData.Staff from;
  private TestData.Staff to;
  private Cookie cookie;

  @BeforeEach
  void deploy() throws Exception {
    roles = new DeployedRoles(postgres);
    roles.apply();
    owner = newStaff(OfficeMembershipRole.OWNER);
    from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(owner);
  }

  @AfterEach
  void remove() throws Exception {
    roles.remove();
  }

  private long delegate(long customer) throws Exception {
    JsonNode response =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/work/handover/transfer",
                        "{\"fromMembershipId\":"
                            + from.membership().getId()
                            + ",\"toMembershipId\":"
                            + to.membership().getId()
                            + ",\"mode\":\"LEAVE\",\"returnOn\":\""
                            + TimeRules.displayDate(Instant.now()).plusDays(2)
                            + "\",\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
                            + customer
                            + ",\"version\":"
                            + customerVersion(customer)
                            + "}]}",
                        cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(response.get("moved").intValue()).isOne();
    return response.get("delegationId").longValue();
  }

  private long manager(long customer) {
    return jdbcTemplate.queryForObject(
        "SELECT managing_membership_id FROM customer WHERE id = ?", Long.class, customer);
  }

  @Test
  void 주기_작업이_꺼진_회원_서버에서_회원_역할로_실제로_돌아온다() throws Exception {
    assertThat(batchEnabled).isFalse();
    long customer = insertCustomer(owner.office().getId(), from.membership().getId(), "고객");
    MemberNoticeWorker worker =
        new MemberNoticeWorker("MEMBER", batchEnabled, jobs, clock, jdbcTemplate);
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.MEMBER,
          () -> {
            long delegation = delegate(customer);
            String url = "/api/work/handover/delegations/" + delegation;
            mockMvc
                .perform(
                    jsonPatchAs(
                        url,
                        "{\"returnOn\":\"" + TimeRules.displayDate(Instant.now()) + "\"}",
                        cookie,
                        null))
                .andExpect(status().isOk());
            worker.start();
            assertThat(worker.running()).contains("delegation-return");
            await()
                .atMost(Duration.ofSeconds(60))
                .untilAsserted(
                    () -> assertThat(manager(customer)).isEqualTo(from.membership().getId()));
            worker.destroy();
            long second = delegate(customer);
            mockMvc
                .perform(
                    jsonPostAs("/api/work/handover/delegations/" + second + "/cancel", "", cookie))
                .andExpect(status().isOk());
          });
    } finally {
      worker.destroy();
    }
  }

  @Test
  void 회원_역할로_업무를_올리고_맡고_되돌리고_내린다() throws Exception {
    RuntimeRoleDataSource.as(
        dataSource,
        DeployedRoles.MEMBER,
        () -> {
          String body =
              "{\"title\":\"올린 업무\",\"dueDate\":\""
                  + TimeRules.displayDate(Instant.now()).plusDays(1)
                  + "\"}";
          long task =
              AuthFlowSupport.json(
                      mockMvc
                          .perform(jsonPostAs("/api/tasks/open", body, cookie))
                          .andExpect(status().isCreated())
                          .andReturn())
                  .get("taskId")
                  .longValue();
          String url = "/api/tasks/" + task;
          Cookie agent = cookieOf(to);
          mockMvc.perform(authedGet("/api/tasks/open", agent)).andExpect(status().isOk());
          mockMvc
              .perform(jsonPostAs(url + "/take", "", agent).header("If-Match", "1"))
              .andExpect(status().isOk());
          mockMvc
              .perform(jsonPostAs(url + "/put-back", "", agent).header("If-Match", "2"))
              .andExpect(status().isOk());
          mockMvc
              .perform(deleteAs(url + "/open", cookie).header("If-Match", "3"))
              .andExpect(status().isOk());
        });
  }

  @Test
  void 배포_검증은_어긋난_권한과_구조를_거부하고_기록이_있으면_되돌리지_않는다() throws Exception {
    roles.assertVerifyRejects(
        MIGRATION,
        List.of(
            "GRANT UPDATE (office_id) ON public.work_delegation TO " + DeployedRoles.MEMBER,
            "GRANT DELETE ON public.work_delegation_item TO " + DeployedRoles.MEMBER,
            "GRANT INSERT ON public.open_task TO " + DeployedRoles.OPERATOR,
            "REVOKE DELETE ON public.open_task FROM " + DeployedRoles.OPERATOR,
            "GRANT SELECT ON public.open_task TO PUBLIC",
            "DROP INDEX public.ix_work_delegation_due",
            "DROP INDEX public.ix_contract_office_manager_open",
            "ALTER TABLE public.open_task DROP COLUMN last_event_id"));
    roles.rehearseRollback(MIGRATION);

    delegate(insertCustomer(owner.office().getId(), from.membership().getId(), "고객"));
    assertThatThrownBy(() -> roles.rehearseRollback(MIGRATION))
        .hasMessageContaining("preserve the schema");
  }

  @Test
  void 새_표를_모르는_판이_구성원을_지워도_위임_기록이_막지_않는다() throws Exception {
    long customer = insertCustomer(owner.office().getId(), from.membership().getId(), "고객");
    long delegation = delegate(customer);
    jdbcTemplate.update(
        "UPDATE customer SET managing_membership_id = ? WHERE id = ?",
        owner.membership().getId(),
        customer);
    jdbcTemplate.update(
        "DELETE FROM work_assignment_event WHERE office_id = ?", owner.office().getId());

    jdbcTemplate.update("DELETE FROM office_membership WHERE id = ?", to.membership().getId());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_delegation WHERE id = ?", Long.class, delegation))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_delegation_item WHERE delegation_id = ?",
                Long.class,
                delegation))
        .isZero();
  }
}
