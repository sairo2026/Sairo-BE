package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.SupportIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportSupportPaymentLockIntegrationTest extends SupportIntegrationTestBase {

  private static final String CLASSIFICATION = "billing:internal-test-office:";
  private static final String OPENING = "billing:live-office-opening:";

  @MockitoSpyBean private StubPaymentGateway spiedGateway;
  @MockitoSpyBean private LiveChargingGuard liveChargingGuard;

  private ResultActions confirm(Cookie cookie, long requestId, JsonNode order) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/import-support-requests/" + requestId + "/payment/confirm",
            "{\"paymentKey\":\"toss_key_1\",\"orderId\":\""
                + order.get("paymentOrderId").asString()
                + "\",\"amount\":"
                + order.get("paymentAmount").longValue()
                + "}",
            cookie));
  }

  private boolean exclusiveLockAvailable(String key) {
    return CompletableFuture.supplyAsync(
            () ->
                jdbcTemplate.queryForObject(
                    "SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))", Boolean.class, key))
        .join();
  }

  @Test
  void 도입_지원_결제를_보내는_동안_분류와_개방_변경은_기다린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long requestId = toQuoted(cookie, uploadCustomers(cookie, "C-1,홍길동,,,"));
    JsonNode order = acceptQuote(cookie, requestId);
    Map<String, Boolean> available = new ConcurrentHashMap<>();
    doAnswer(
            invocation -> {
              available.put(CLASSIFICATION, exclusiveLockAvailable(CLASSIFICATION + officeId));
              available.put(OPENING, exclusiveLockAvailable(OPENING + officeId));
              return invocation.callRealMethod();
            })
        .when(spiedGateway)
        .confirm(any());

    confirm(cookie, requestId, order).andExpect(status().isOk());

    assertThat(available).containsEntry(CLASSIFICATION, false).containsEntry(OPENING, false);
    assertThat(exclusiveLockAvailable(CLASSIFICATION + officeId)).isTrue();
  }

  @Test
  void 도입_지원_결제는_신청을_잠근_뒤_개방이_닫혔으면_보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long requestId = toQuoted(cookie, uploadCustomers(cookie, "C-1,홍길동,,,"));
    JsonNode order = acceptQuote(cookie, requestId);
    doCallRealMethod()
        .doThrow(new BusinessException(ErrorCode.FEATURE_NOT_OPEN))
        .when(liveChargingGuard)
        .requireChargeAllowed(any());

    assertError(confirm(cookie, requestId, order), ErrorCode.FEATURE_NOT_OPEN);

    assertThat(spiedGateway.confirms()).isEmpty();
  }
}
