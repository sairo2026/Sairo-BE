package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.migration.service.ImportSupportPaymentService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.dto.request.OpsInternalTestRequests.InternalTestOfficeRequest;
import com.sairo.be.domain.ops.service.OpsInternalTestService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.SupportIntegrationTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportSupportPaymentLockIntegrationTest extends SupportIntegrationTestBase {

  private static final String CLASSIFICATION = "billing:internal-test-office:";
  private static final String OPENING = "billing:live-office-opening:";

  @Autowired private ImportSupportPaymentService payments;
  @Autowired private OpsInternalTestService internalTests;
  @Autowired private OperatorStepUpState operatorStepUp;
  @MockitoSpyBean private StubPaymentGateway spiedGateway;
  @MockitoSpyBean private LiveChargingGuard liveChargingGuard;

  private Object originalClassifiable;
  private Cookie cookie;
  private long officeId;
  private long operatorId;
  private long requestId;
  private JsonNode order;

  @BeforeEach
  void acceptedRequest() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    officeId = owner.office().getId();
    requestId = toQuoted(cookie, uploadCustomers(cookie, "C-1,홍길동,,,"));
    order = acceptQuote(cookie, requestId);
    operatorId = new BillingFixtures(jdbcTemplate).creatorOperator();
    originalClassifiable = ReflectionTestUtils.getField(internalTests, "classifiableOfficeIds");
    ReflectionTestUtils.setField(internalTests, "classifiableOfficeIds", Set.of(officeId));
  }

  @AfterEach
  void restoreClassifiable() {
    ReflectionTestUtils.setField(internalTests, "classifiableOfficeIds", originalClassifiable);
  }

  private ResultActions confirm() throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/import-support-requests/" + requestId + "/payment/confirm",
            "{\"paymentKey\":\"toss_key_1\",\"orderId\":\""
                + orderId()
                + "\",\"amount\":"
                + order.get("paymentAmount").longValue()
                + "}",
            cookie));
  }

  private ResultActions cancel() throws Exception {
    return mockMvc.perform(
        postWithVersion(
            "/api/import-support-requests/" + requestId + "/cancel",
            "{}",
            cookie,
            supportVersion(requestId)));
  }

  private String orderId() {
    return order.get("paymentOrderId").asString();
  }

  private ErrorCode classify() {
    MockHttpSession session = new MockHttpSession();
    operatorStepUp.grant(session);
    try {
      internalTests.classify(operatorId, officeId, new InternalTestOfficeRequest("시험 분류"), session);
      return null;
    } catch (BusinessException e) {
      return e.getErrorCode();
    }
  }

  private boolean exclusiveLockAvailable(String key) {
    return CompletableFuture.supplyAsync(
            () ->
                jdbcTemplate.queryForObject(
                    "SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))", Boolean.class, key))
        .join();
  }

  @Test
  void 도입_지원_결제는_신청을_잠근_뒤_분류와_개방을_함께_잠그고_다시_확인한다() throws Exception {
    Map<String, Boolean> available = new ConcurrentHashMap<>();
    AtomicInteger checks = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (checks.incrementAndGet() == 2) {
                available.put(CLASSIFICATION, exclusiveLockAvailable(CLASSIFICATION + officeId));
                available.put(OPENING, exclusiveLockAvailable(OPENING + officeId));
              }
              return invocation.callRealMethod();
            })
        .when(liveChargingGuard)
        .requireChargeAllowed(any());

    confirm().andExpect(status().isOk());

    assertThat(available).containsEntry(CLASSIFICATION, false).containsEntry(OPENING, false);
    assertThat(exclusiveLockAvailable(CLASSIFICATION + officeId)).isTrue();
  }

  @Test
  void 도입_지원_결제는_신청을_잠근_뒤_개방이_닫혔으면_보내지_않는다() throws Exception {
    doCallRealMethod()
        .doThrow(new BusinessException(ErrorCode.FEATURE_NOT_OPEN))
        .when(liveChargingGuard)
        .requireChargeAllowed(any());

    assertError(confirm(), ErrorCode.FEATURE_NOT_OPEN);

    assertThat(spiedGateway.confirms()).isEmpty();
  }

  @Test
  void 도입_지원_결제를_보내는_동안_분류를_기다리게_하지_않고_거절한다() throws Exception {
    AtomicReference<Optional<ErrorCode>> refused = new AtomicReference<>(Optional.empty());
    doAnswer(
            invocation -> {
              CompletableFuture<ErrorCode> classification =
                  CompletableFuture.supplyAsync(this::classify);
              try {
                refused.set(Optional.ofNullable(classification.get(5, TimeUnit.SECONDS)));
              } catch (TimeoutException e) {
                refused.set(Optional.empty());
              }
              return invocation.callRealMethod();
            })
        .when(spiedGateway)
        .confirm(any());

    confirm().andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"));

    assertThat(refused.get()).contains(ErrorCode.PAYMENT_VERIFYING);
  }

  @Test
  void 도입_지원_결제의_응답을_잃으면_원주문으로_확정될_때까지_분류를_거절한다() throws Exception {
    paymentGateway.throwOnNextCharge(new IllegalStateException("timeout"));
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);

    assertThat(classify()).isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    paymentGateway.resolve(orderId(), PaymentStatus.SUCCEEDED);
    confirm().andExpect(status().isOk());
    assertThat(classify()).isNull();
  }

  @Test
  void 도입_지원_결제의_응답을_잃으면_신청을_취소하고_새_주문을_만들_수_없다() throws Exception {
    paymentGateway.throwOnNextCharge(new IllegalStateException("timeout"));
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);

    assertError(cancel(), ErrorCode.PAYMENT_VERIFYING);

    assertThat(supportStatus(requestId)).isEqualTo("ACCEPTED");
  }

  @Test
  void 도입_지원_결제의_응답을_잃은_뒤_다시_호출하면_승인을_다시_보내지_않고_원주문을_조회한다() throws Exception {
    paymentGateway.throwOnNextCharge(new IllegalStateException("timeout"));
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);

    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);
    assertThat(spiedGateway.confirms()).hasSize(1);

    paymentGateway.resolve(orderId(), PaymentStatus.SUCCEEDED);
    confirm().andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"));
    assertThat(spiedGateway.confirms()).hasSize(1);
    assertError(confirm(), ErrorCode.INVALID_TRANSITION);
  }

  private void agePayment() {
    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = now() - interval '2 hours'"
            + " WHERE job_name = 'import-support-payment'");
  }

  @Test
  void 고객이_다시_호출하지_않아도_배치가_원주문_조회로_확정한다() throws Exception {
    paymentGateway.throwOnNextCharge(new IllegalStateException("timeout"));
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);
    assertThat(payments.settleUnfinished()).isZero();

    paymentGateway.resolve(orderId(), PaymentStatus.SUCCEEDED);
    assertThat(payments.settleUnfinished()).isEqualTo(1);
    assertThat(payments.settleUnfinished()).isZero();

    assertThat(supportStatus(requestId)).isEqualTo("PAID");
    assertThat(spiedGateway.confirms()).hasSize(1);
  }

  @Test
  void 주문이_조회되지_않으면_한_시간_동안_확인_중이고_그_뒤에만_실패로_확정한다() throws Exception {
    paymentGateway.throwOnNextCharge(new IllegalStateException("timeout"));
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);
    paymentGateway.forgetOrder(orderId());
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);

    agePayment();
    assertError(confirm(), ErrorCode.PAYMENT_FAILED);
    assertThat(spiedGateway.confirms()).hasSize(1);

    confirm().andExpect(status().isOk());
    assertThat(spiedGateway.confirms()).hasSize(2);
  }

  @Test
  void 도입_지원_결제를_보내는_작업자가_살아_있으면_실패로_확정하지_않는다() throws Exception {
    AtomicInteger settled = new AtomicInteger(-1);
    doAnswer(
            invocation -> {
              agePayment();
              settled.set(
                  CompletableFuture.supplyAsync(payments::settleUnfinished)
                      .get(5, TimeUnit.SECONDS));
              return invocation.callRealMethod();
            })
        .when(spiedGateway)
        .confirm(any());

    confirm().andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"));

    assertThat(settled).hasValue(0);
    assertThat(spiedGateway.confirms()).hasSize(1);
  }

  @Test
  void 확인_중인_결제가_실패로_확정되면_신청을_취소할_수_있다() throws Exception {
    paymentGateway.throwOnNextCharge(new IllegalStateException("timeout"));
    assertError(confirm(), ErrorCode.PAYMENT_VERIFYING);
    paymentGateway.resolve(orderId(), PaymentStatus.FAILED);

    assertThat(payments.settleUnfinished()).isEqualTo(1);

    assertThat(classify()).isNull();
    cancel().andExpect(status().isOk());
    assertThat(supportStatus(requestId)).isEqualTo("CANCELLED");
  }
}
