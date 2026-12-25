package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@IntegrationTest
class OpsLiveBillingIntegrationTest extends OpsConsoleTestBase {

  private static final String ROOT = "/api/ops/billing/live-billing-offices";

  private BillingFixtures fixtures;
  private Cookie billing;
  private long freshOfficeId;
  private long paidOfficeId;

  @BeforeEach
  void setUp() {
    fixtures = new BillingFixtures(jdbcTemplate);
    billing = sessionOf(operator("박결제", OperatorRole.BILLING));
    TestData.Staff fresh = staff(OfficeMembershipRole.OWNER);
    freshOfficeId = fresh.office().getId();
    fixtures.subscription(freshOfficeId).status("PRE_PAYMENT").insert();

    TestData.Staff paid = staff(OfficeMembershipRole.OWNER);
    paidOfficeId = paid.office().getId();
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    Instant now = Instant.now();
    long subscriptionId =
        fixtures
            .subscription(paidOfficeId)
            .status("ACTIVE")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    long consentId =
        fixtures.consent(subscriptionId, paid.user().getId(), paidOfficeId, 33_000, 3_000, 33_000);
    fixtures
        .invoice(paidOfficeId, subscriptionId, consentId)
        .amount(33_000)
        .status("PAID")
        .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
        .insert();
  }

  private static String reason() {
    return "{\"reason\":\"현장 시연 사무소 개방\"}";
  }

  private static String close(boolean confirm) {
    return "{\"reason\":\"시연 종료\",\"confirmOpenPaidSubscription\":" + confirm + "}";
  }

  private long events(long officeId) {
    return count(
        "SELECT count(*) FROM billing_live_office_opening_event WHERE office_id = ?", officeId);
  }

  @Test
  void 세션이_없으면_401이고_결제담당이_아니면_403이며_재인증이_없으면_쓰기는_401이다() throws Exception {
    Cookie support = sessionOf(operator("김지원", OperatorRole.SUPPORT));
    assertError(mockMvc.perform(get(ROOT)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get(ROOT).cookie(support)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(get(ROOT + "/" + freshOfficeId).cookie(support)), ErrorCode.FORBIDDEN);
    assertError(post(ROOT + "/" + freshOfficeId + "/open", reason(), support), ErrorCode.FORBIDDEN);
    assertError(
        post(ROOT + "/" + freshOfficeId + "/close", close(true), support), ErrorCode.FORBIDDEN);
    assertError(
        post(ROOT + "/" + freshOfficeId + "/open", reason(), billing), ErrorCode.STEP_UP_REQUIRED);
    assertThat(events(freshOfficeId)).isZero();
    assertThat(auditCount("LIVE_BILLING_OFFICE_OPEN")).isZero();
  }

  @Test
  void 대표와_직원_세션으로는_호출할_수_없고_이력도_남지_않는다() throws Exception {
    for (OfficeMembershipRole role :
        new OfficeMembershipRole[] {OfficeMembershipRole.OWNER, OfficeMembershipRole.AGENT}) {
      TestData.Staff member = verifiedStaff(role);
      Cookie memberCookie = memberSession(member);

      assertError(
          post(ROOT + "/" + member.office().getId() + "/open", reason(), memberCookie),
          ErrorCode.UNAUTHENTICATED);
      assertError(
          post(ROOT + "/" + member.office().getId() + "/close", close(true), memberCookie),
          ErrorCode.UNAUTHENTICATED);
      assertError(mockMvc.perform(get(ROOT).cookie(memberCookie)), ErrorCode.UNAUTHENTICATED);
    }
    assertThat(count("SELECT count(*) FROM billing_live_office_opening_event")).isZero();
  }

  @Test
  void 기본은_닫힘이고_열기와_닫기는_이력과_감사_로그를_같이_남긴다() throws Exception {
    stepUp(billing);
    mockMvc
        .perform(get(ROOT + "/" + freshOfficeId).cookie(billing))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.open").value(false))
        .andExpect(jsonPath("$.firstPaymentCompleted").value(false))
        .andExpect(jsonPath("$.lastAction").doesNotExist());
    mockMvc.perform(get(ROOT).cookie(billing)).andExpect(jsonPath("$.length()").value(0));

    post(ROOT + "/" + freshOfficeId + "/open", reason(), billing)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.open").value(true))
        .andExpect(jsonPath("$.lastAction").value("OPEN"))
        .andExpect(jsonPath("$.reason").value("현장 시연 사무소 개방"));
    mockMvc
        .perform(get(ROOT).cookie(billing))
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].officeId").value(freshOfficeId));
    assertThat(auditCount("LIVE_BILLING_OFFICE_OPEN")).isEqualTo(1L);

    post(ROOT + "/" + freshOfficeId + "/close", close(false), billing)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.open").value(false))
        .andExpect(jsonPath("$.lastAction").value("CLOSE"));
    mockMvc.perform(get(ROOT).cookie(billing)).andExpect(jsonPath("$.length()").value(0));
    assertThat(auditCount("LIVE_BILLING_OFFICE_CLOSE")).isEqualTo(1L);
    assertThat(events(freshOfficeId)).isEqualTo(2L);
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE target_type = 'OFFICE' AND target_id = ?"
                    + " AND detail IN ('현장 시연 사무소 개방', '시연 종료')",
                freshOfficeId))
        .isEqualTo(2L);
    assertThat(events(paidOfficeId)).isZero();
  }

  @Test
  void 중복_열기와_닫기_없는_사무소_폐업_사무소는_거절하고_이력을_늘리지_않는다() throws Exception {
    stepUp(billing);
    assertError(
        post(ROOT + "/" + freshOfficeId + "/close", close(true), billing),
        ErrorCode.INVALID_TRANSITION);
    post(ROOT + "/" + freshOfficeId + "/open", reason(), billing).andExpect(status().isOk());
    assertError(
        post(ROOT + "/" + freshOfficeId + "/open", reason(), billing),
        ErrorCode.INVALID_TRANSITION);
    assertError(post(ROOT + "/999999/open", reason(), billing), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(post(ROOT + "/999999/close", close(true), billing), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(get(ROOT + "/999999").cookie(billing)), ErrorCode.RESOURCE_NOT_FOUND);

    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", paidOfficeId);
    assertError(
        post(ROOT + "/" + paidOfficeId + "/open", reason(), billing), ErrorCode.INVALID_TRANSITION);
    assertThat(events(freshOfficeId)).isEqualTo(1L);
    assertThat(events(paidOfficeId)).isZero();
  }

  @Test
  void 사유가_비어_있으면_거절한다() throws Exception {
    stepUp(billing);

    post(ROOT + "/" + freshOfficeId + "/open", "{\"reason\":\"  \"}", billing)
        .andExpect(status().isBadRequest());
    post(ROOT + "/" + freshOfficeId + "/open", "{}", billing).andExpect(status().isBadRequest());
    assertThat(events(freshOfficeId)).isZero();
  }

  @Test
  void 첫_결제를_마친_사무소는_확인_없이는_닫을_수_없고_확인하면_닫는다() throws Exception {
    stepUp(billing);
    post(ROOT + "/" + paidOfficeId + "/open", reason(), billing)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.firstPaymentCompleted").value(true));

    assertError(
        post(ROOT + "/" + paidOfficeId + "/close", "{\"reason\":\"종료\"}", billing),
        ErrorCode.LIVE_BILLING_CLOSE_CONFIRMATION_REQUIRED);
    assertError(
        post(ROOT + "/" + paidOfficeId + "/close", close(false), billing),
        ErrorCode.LIVE_BILLING_CLOSE_CONFIRMATION_REQUIRED);
    assertThat(events(paidOfficeId)).isEqualTo(1L);
    assertThat(auditCount("LIVE_BILLING_OFFICE_CLOSE")).isZero();

    post(ROOT + "/" + paidOfficeId + "/close", close(true), billing)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.open").value(false));
    assertThat(events(paidOfficeId)).isEqualTo(2L);
  }

  @Test
  void 연체_구독만_있어도_첫_결제_완료로_보고_확인을_요구한다() throws Exception {
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'PAST_DUE_GRACE' WHERE office_id = ?", paidOfficeId);
    jdbcTemplate.update("DELETE FROM billing_invoice WHERE office_id = ?", paidOfficeId);
    stepUp(billing);
    post(ROOT + "/" + paidOfficeId + "/open", reason(), billing)
        .andExpect(jsonPath("$.firstPaymentCompleted").value(true));

    assertError(
        post(ROOT + "/" + paidOfficeId + "/close", close(false), billing),
        ErrorCode.LIVE_BILLING_CLOSE_CONFIRMATION_REQUIRED);
  }

  @Test
  void 환경_허용_여부를_상태에_함께_알려_준다() throws Exception {
    stepUp(billing);

    mockMvc
        .perform(get(ROOT + "/" + freshOfficeId).cookie(billing))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.allowedByEnvironment").isBoolean());
  }

  @Test
  void 이력은_지우거나_고칠_수_없다() throws Exception {
    stepUp(billing);
    post(ROOT + "/" + freshOfficeId + "/open", reason(), billing).andExpect(status().isOk());

    assertDurable("UPDATE billing_live_office_opening_event SET reason = '고침'");
    assertDurable("DELETE FROM billing_live_office_opening_event");
  }

  private void assertDurable(String sql) {
    assertThatThrownBy(() -> jdbcTemplate.update(sql))
        .rootCause()
        .isInstanceOfSatisfying(
            SQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("55000");
              assertThat(failure.getMessage()).contains("durable");
            });
  }
}
