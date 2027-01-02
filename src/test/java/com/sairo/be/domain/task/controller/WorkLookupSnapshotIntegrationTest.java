package com.sairo.be.domain.task.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class WorkLookupSnapshotIntegrationTest extends CustomerIntegrationTestBase {

  @MockitoSpyBean private WorkRepository workRepository;
  @Autowired private PlatformTransactionManager transactionManager;

  private JsonNode lookup(Cookie cookie, Object ids) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/work/lookup?targetType=CUSTOMER&ids=" + ids, cookie))
                .andExpect(status().isOk())
                .andReturn())
        .get("items");
  }

  private void move(long office, long customer, String action, long from, long to, long actor) {
    jdbcTemplate.update(
        "UPDATE customer SET managing_membership_id = ? WHERE id = ?", to, customer);
    jdbcTemplate.update(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " from_membership_id, to_membership_id, origin_membership_id, actor_membership_id,"
            + " created_at) VALUES (?, 'CUSTOMER', ?, ?, ?, ?, ?, ?, now())",
        office,
        customer,
        action,
        from,
        to,
        from,
        actor);
  }

  @Test
  void 번호로_조회하는_사이_인계가_저장돼도_담당자와_배정_이력이_같은_시점이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var first = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var second = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long ownerId = owner.membership().getId();
    long firstId = first.membership().getId();
    long secondId = second.membership().getId();
    long customer = insertCustomer(office, ownerId, "합성고객");
    move(office, customer, "HANDOVER", ownerId, firstId, ownerId);
    var other = new TransactionTemplate(transactionManager);
    other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    AtomicBoolean moved = new AtomicBoolean();
    doAnswer(
            invocation -> {
              Object assignees = invocation.callRealMethod();
              if (moved.compareAndSet(false, true)) {
                other.executeWithoutResult(
                    status -> move(office, customer, "HANDOVER", firstId, secondId, firstId));
              }
              return assignees;
            })
        .when(workRepository)
        .assignees(anyLong(), any(), any(), any());

    JsonNode during = lookup(cookieOf(owner), customer).get(0);
    JsonNode after = lookup(cookieOf(owner), customer).get(0);

    assertThat(moved).isTrue();
    assertThat(during.get("assigneeMembershipId").longValue()).isEqualTo(firstId);
    assertThat(during.get("assignedByMembershipId").longValue()).isEqualTo(ownerId);
    assertThat(after.get("assigneeMembershipId").longValue()).isEqualTo(secondId);
    assertThat(after.get("assignedByMembershipId").longValue()).isEqualTo(firstId);
  }

  @Test
  void 배정_이력이_여러_건이면_대상마다_공유를_뺀_마지막_배정을_답한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long ownerId = owner.membership().getId();
    long agentId = agent.membership().getId();
    long moved = insertCustomer(office, ownerId, "합성고객");
    long untouched = insertCustomer(office, ownerId, "배정 이력 없음");
    long returned = insertCustomer(office, ownerId, "되돌린 고객");
    for (long customer : List.of(moved, returned)) {
      for (int i = 0; i < 3; i++) {
        move(office, customer, "HANDOVER", ownerId, agentId, ownerId);
        move(office, customer, "RECALL", agentId, ownerId, ownerId);
      }
    }
    move(office, moved, "ASSIGN", ownerId, agentId, ownerId);
    move(office, moved, "SHARE", agentId, agentId, agentId);

    JsonNode items = lookup(cookieOf(owner), moved + "," + untouched + "," + returned);

    assertThat(items).hasSize(3);
    assertThat(items.get(0).get("action").asString()).isEqualTo("ASSIGN");
    assertThat(items.get(0).get("assignedByMembershipId").longValue()).isEqualTo(ownerId);
    assertThat(items.get(1).get("action").isNull()).isTrue();
    assertThat(items.get(2).get("action").asString()).isEqualTo("RECALL");
  }
}
