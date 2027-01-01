package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.service.CustomerGuard;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerTimelineSnapshotIntegrationTest extends CustomerIntegrationTestBase {

  @MockitoSpyBean private CustomerGuard guard;
  @Autowired private PlatformTransactionManager transactionManager;

  private AtomicBoolean afterFirstFind(Runnable change) {
    var other = new TransactionTemplate(transactionManager);
    other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    AtomicBoolean changed = new AtomicBoolean();
    doAnswer(
            invocation -> {
              Object found = invocation.callRealMethod();
              if (changed.compareAndSet(false, true)) {
                other.executeWithoutResult(status -> change.run());
              }
              return found;
            })
        .when(guard)
        .find(any(), any());
    return changed;
  }

  private JsonNode timeline(long customer, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet("/api/customers/" + customer + "/timeline", cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  @Test
  void 활동_기록을_읽는_사이_고객이_지워져도_오류가_없고_다음_조회부터_없다고_답한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "지워질 고객");
    AtomicBoolean deleted =
        afterFirstFind(() -> jdbcTemplate.update("DELETE FROM customer WHERE id = ?", customer));

    JsonNode during = timeline(customer, cookie);

    assertThat(deleted).isTrue();
    assertThat(during.get("customerId").longValue()).isEqualTo(customer);
    assertError(
        mockMvc.perform(authedGet("/api/customers/" + customer + "/timeline", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 활동_기록을_읽는_사이_고객이_합쳐지면_합치기_전_자료만_답한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long kept = insertCustomer(office, member, "남은 고객");
    long merged = insertCustomer(office, member, "합쳐질 고객");
    for (long customer : new long[] {kept, merged}) {
      jdbcTemplate.update(
          "INSERT INTO customer_consultation (customer_id, occurred_at, author_membership_id,"
              + " content, consultation_type) VALUES (?, '2026-02-01T00:00:00Z', ?, ?,"
              + " 'FOLLOWUP')",
          customer,
          member,
          customer == kept ? "남은 상담" : "합쳐질 상담");
    }
    AtomicBoolean joined = afterFirstFind(() -> mergeRow(kept, merged, member));

    JsonNode during = timeline(merged, cookie);
    JsonNode after = timeline(merged, cookie);

    assertThat(joined).isTrue();
    assertThat(during.get("customerId").longValue()).isEqualTo(merged);
    assertThat(during.get("items").toString()).contains("합쳐질 상담").doesNotContain("남은 상담");
    assertThat(after.get("customerId").longValue()).isEqualTo(kept);
    assertThat(after.get("items").toString()).contains("합쳐질 상담").contains("남은 상담");
  }
}
