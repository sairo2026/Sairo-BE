package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 대표 단독 결정이 열린 모든 경로에서, 대표가 아닌 운영자는 본인이 만든·제안한·승인한 건을 혼자 마칠 수 없다. 운영자는 필요한 일반 역할을 모두 가진 겸직자로 두어 역할
 * 부족이 아니라 자기 결정 규칙으로 막히는지 본다.
 */
@IntegrationTest
class RepresentativeSoloPathIntegrationTest extends OpsConsoleTestBase {

  private record SoloPath(String name, Callable<ResultActions> selfDecision, ErrorCode expected) {}

  @Test
  void ordinaryOperatorCannotSelfDecideOnAnyRepresentativeSoloPath() throws Exception {
    Operator ordinary =
        operator("일반 겸직", OperatorRole.SECURITY_ADMIN, OperatorRole.OPS, OperatorRole.BILLING);
    Cookie session = sessionOf(ordinary);
    stepUp(session);
    Instant now = Instant.now();
    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);

    Instant effective = now.plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String policy =
        "{\"action\":\"EXTEND\",\"effectiveAt\":\""
            + effective
            + "\",\"joinedFrom\":\"2026-12-07\",\"joinedThrough\":\"2027-04-30\","
            + "\"freeCalendarMonths\":3,\"evidenceReference\":\"ORDINARY-SOLO-POLICY\"}";
    long policyId = idOf(post("/api/ops/launch-promotion-policies", policy, session), "id");

    Office targetOffice = staff(OfficeMembershipRole.OWNER).office();
    String target =
        "{\"registrationAuthority\":\""
            + targetOffice.getRegistrationAuthority()
            + "\",\"realEstateLicenseNumber\":\""
            + targetOffice.getRealEstateLicenseNumber()
            + "\",\"offer\":\"INTERVIEW\",\"evidenceReference\":\"ORDINARY-SOLO-TARGET\"}";
    long targetId = idOf(post("/api/ops/launch-promotion-targets", target, session), "id");

    fixtures.standardPrice("2026-SOLO", now.minus(400, ChronoUnit.DAYS));
    String campaign =
        "{\"name\":\"일반 혜택\",\"code\":\"ORDINARY-SOLO-2026\",\"applicationStartsAt\":\""
            + kst(now.minusSeconds(60))
            + "\",\"applicationEndsAt\":\""
            + kst(now.plusSeconds(86_400))
            + "\",\"freeMonths\":2,\"maxOffices\":1}";
    long campaignId = idOf(post("/api/ops/promotions/campaigns", campaign, session), "id");

    long priceId =
        idOf(
            post(
                "/api/ops/price-schedules",
                "{\"soloAmount\":39900,\"teamFirstExtra\":10000,\"teamAfterFourExtra\":8000,"
                    + "\"effectiveAt\":\"2031-05-01T00:00:00+09:00\","
                    + "\"noticeAt\":\"2031-03-01T00:00:00+09:00\"}",
                session),
            "scheduleId");

    long eventId =
        idOf(
            post(
                "/api/ops/trial-events",
                "{\"name\":\"일반 체험\",\"startsAt\":\""
                    + kst(now.plus(Duration.ofDays(40)))
                    + "\",\"endsAt\":\""
                    + kst(now.plus(Duration.ofDays(50)))
                    + "\"}",
                session),
            "eventId");

    TestData.Staff trialOwner = staff(OfficeMembershipRole.OWNER);
    long startEvent =
        fixtures.trialEvent(
            "START_CUSTOMER",
            "FIXED_END",
            now.minus(Duration.ofDays(1)),
            now.plus(Duration.ofDays(30)),
            now.plus(Duration.ofDays(60)),
            "ACTIVE");
    long startPrice =
        fixtures.price(
            "2031-SOLO-START",
            "START_CUSTOMER",
            now.plus(Duration.ofDays(60)),
            "SCHEDULED",
            29_900);
    long general =
        fixtures.trialEvent(
            "GENERAL",
            "DURATION",
            now.minus(Duration.ofDays(20)),
            now.minus(Duration.ofDays(10)),
            null,
            "ENDED");
    fixtures
        .subscription(trialOwner.office().getId())
        .status("TRIAL")
        .trial(general, now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(10)))
        .insert();
    long agreementId =
        idOf(
            post(
                "/api/ops/start-customer-agreements",
                "{\"officeId\":"
                    + trialOwner.office().getId()
                    + ",\"trialEventId\":"
                    + startEvent
                    + ",\"priceScheduleId\":"
                    + startPrice
                    + ",\"contractedOn\":\""
                    + TimeRules.displayDate(now)
                    + "\",\"contractReference\":\"SC-SOLO\",\"weeklyUseConfirmed\":true,"
                    + "\"monthlyInterviewConfirmed\":true,\"agreementTextVersion\":\"SC-2026-11\"}",
                session),
            "agreementId");

    TestData.Staff payer = staff(OfficeMembershipRole.OWNER);
    long subscriptionId =
        fixtures
            .subscription(payer.office().getId())
            .status("ACTIVE")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    long consentId =
        fixtures.consent(
            subscriptionId, payer.user().getId(), payer.office().getId(), 33_000, 3_000, 33_000);
    long firstSend =
        policyRefund(fixtures, payer, subscriptionId, consentId, 0, ordinary, "APPROVED", false);
    long resend =
        policyRefund(fixtures, payer, subscriptionId, consentId, 1, ordinary, "APPROVED", true);
    long failed =
        policyRefund(fixtures, payer, subscriptionId, consentId, 2, ordinary, "FAILED", true);

    List<SoloPath> paths =
        List.of(
            new SoloPath(
                "출시 혜택 정책 승인",
                () ->
                    post(
                        "/api/ops/launch-promotion-policies/" + policyId + "/approve",
                        policy,
                        session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "특별 혜택 대상 승인",
                () ->
                    post(
                        "/api/ops/launch-promotion-targets/" + targetId + "/approve",
                        target,
                        session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "프로모션 캠페인 활성화",
                () ->
                    post(
                        "/api/ops/promotions/campaigns/" + campaignId + "/activate", "{}", session),
                ErrorCode.INVALID_TRANSITION),
            new SoloPath(
                "요금표 승인",
                () -> post("/api/ops/price-schedules/" + priceId + "/approve", "", session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "체험 이벤트 승인",
                () -> post("/api/ops/trial-events/" + eventId + "/approve", "", session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "정액 시작 고객 합의 승인",
                () ->
                    mockMvc.perform(
                        jsonPost(
                                "/api/ops/start-customer-agreements/" + agreementId + "/approve",
                                "",
                                session)
                            .header("If-Match", "1")),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "정책 외 보상 환불 첫 실행",
                () -> post("/api/ops/refund-requests/" + firstSend + "/execute", "", session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "정책 외 보상 환불 재실행",
                () -> post("/api/ops/refund-requests/" + resend + "/execute", "", session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "정책 외 보상 환불 직접 처리",
                () ->
                    post(
                        "/api/ops/refund-requests/" + failed + "/resolve-manually",
                        "{\"reference\":\"TOSS-CANCEL-1\",\"reason\":\"관리자 화면에서 직접 취소\","
                            + "\"pgCancelConfirmed\":true}",
                        session),
                ErrorCode.SELF_APPROVAL_FORBIDDEN),
            new SoloPath(
                "본인 역할 변경",
                () ->
                    post(
                        "/api/ops/operators/" + ordinary.id() + "/roles",
                        "{\"roles\":[\"SECURITY_ADMIN\",\"OPS\",\"BILLING\",\"EXEC_VIEW\"]}",
                        session),
                ErrorCode.FORBIDDEN));

    for (SoloPath path : paths) {
      try {
        assertError(path.selfDecision().call(), path.expected());
      } catch (AssertionError e) {
        throw new AssertionError(path.name() + ": " + e.getMessage(), e);
      }
    }

    assertThat(auditCount("REPRESENTATIVE_DECISION")).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE id = ?"
                    + " AND approved_at IS NULL",
                policyId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_target WHERE id = ?"
                    + " AND approved_by_operator_id IS NULL",
                targetId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM promotion_campaign WHERE id = ? AND status = 'DRAFT'",
                campaignId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM price_schedule WHERE id = ? AND approved_by_operator_id IS NULL",
                priceId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM trial_event WHERE id = ? AND approved_by_operator_id IS NULL",
                eventId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_start_customer_agreement WHERE id = ?"
                    + " AND approved_by_operator_id IS NULL",
                agreementId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM refund_request WHERE id IN (?, ?, ?)"
                    + " AND status IN ('APPROVED', 'FAILED')",
                firstSend,
                resend,
                failed))
        .isEqualTo(3);
    assertThat(
            count(
                "SELECT count(*) FROM operator_role_assignment WHERE operator_account_id = ?",
                ordinary.id()))
        .isEqualTo(3);
  }

  private long policyRefund(
      BillingFixtures fixtures,
      TestData.Staff payer,
      long subscriptionId,
      long consentId,
      int index,
      Operator reviewer,
      String status,
      boolean sentBefore) {
    Instant periodStart = Instant.now().minus(Duration.ofDays(400L - index * 40L));
    long invoiceId =
        fixtures
            .invoice(payer.office().getId(), subscriptionId, consentId)
            .amount(30_000)
            .status("PAID")
            .period(periodStart, periodStart.plus(Duration.ofDays(30)))
            .insert();
    boolean failed = "FAILED".equals(status);
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount, pg_idempotency_key, pg_requested_at,"
            + " failure_reason, resolved_at, reviewed_by_operator_id, reviewed_at)"
            + " VALUES (?, ?, 'POLICY_COMPENSATION', 'POLICY_COMPENSATION', ?, ?, 5000, ?, ?, ?, ?,"
            + " ?, now()) RETURNING id",
        Long.class,
        payer.office().getId(),
        invoiceId,
        9_000L + index,
        status,
        failed ? "12345678-aaaa-4bbb-8ccc-12345678900" + index : null,
        sentBefore ? Timestamp.from(Instant.now().minusSeconds(3_600)) : null,
        failed ? "결제대행사가 취소를 거절했습니다. 코드 STUB" : null,
        failed ? Timestamp.from(Instant.now().minusSeconds(3_000)) : null,
        reviewer.id());
  }

  private static long idOf(ResultActions result, String field) throws Exception {
    String body =
        result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
    return Long.parseLong(body.replaceAll("(?s).*?\"" + field + "\":(\\d+).*", "$1"));
  }

  private static String kst(Instant at) {
    return OffsetDateTime.ofInstant(at, ZoneOffset.ofHours(9)).toString();
  }
}
