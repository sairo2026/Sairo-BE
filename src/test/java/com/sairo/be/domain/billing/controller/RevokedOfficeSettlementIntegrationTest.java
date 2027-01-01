package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AccessJudgement;
import com.sairo.be.domain.auth.service.OfficeWriteRestrictionJudge;
import com.sairo.be.domain.billing.dto.request.SubscriptionPurchaseConsentRequest;
import com.sairo.be.domain.billing.dto.response.SubscriptionCurrentResponse.ReapprovalRestart;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.service.AuthSuspensionService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.PurchaseConsentService;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.ops.dto.request.OpsOfficeReapproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.dto.response.OpsOfficeReapproveResponse;
import com.sairo.be.domain.ops.service.OfficeRevocationService;
import com.sairo.be.domain.ops.service.OperatorRegistrationReviewService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.billing.revoked-office-settlement-enabled=true")
class RevokedOfficeSettlementIntegrationTest extends PaymentTestBase {

  @Autowired private OfficeRevocationService revocations;
  @Autowired private OperatorRegistrationReviewService registrations;
  @Autowired private AuthSuspensionService suspensions;
  @Autowired private BillingJobService jobs;
  @Autowired private DirectPaymentService payments;
  @Autowired private PurchaseConsentService consents;
  @Autowired private SubscriptionCurrentService current;
  @Autowired private ReconciliationAlertService alerts;
  @Autowired private AccessContextService access;
  @Autowired private OfficeWriteRestrictionJudge writes;

  @Test
  void 인증을_취소하면_구독을_멈추고_남은_기간은_취소_시각_기준으로_접수만_한다() {
    Ready ready = active();
    long paid = paidInvoice(ready);
    long unpaid = invoice(ready, "FAILED");

    revoke(ready);

    Instant revokedAt = revokedAt(ready);
    assertThat(status(ready)).isEqualTo("SUSPENDED");
    assertThat(time("SELECT suspended_at FROM subscription WHERE id = ?", ready.subscriptionId()))
        .isEqualTo(revokedAt);
    assertThat(invoiceStatus(unpaid)).isEqualTo("CANCELLED");
    assertThat(invoiceStatus(paid)).isEqualTo("PAID");
    assertReceivedAsOf(paid, revokedAt);
    assertThat(paymentGateway.cancels()).isEmpty();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(latestConsentAgreed(ready)).isFalse();
    assertThat(notices(ready))
        .contains(TimeRules.displayDate(revokedAt.plus(30, ChronoUnit.DAYS)).toString());

    jobs.runAll(Instant.now());
    suspensions.settleRevokedOffice(officeId(ready));

    assertThat(refunds(ready)).isEqualTo(1);
    assertThat(status(ready)).isEqualTo("SUSPENDED");
  }

  @Test
  void 스위치를_켜기_전에_취소된_사무소도_정기_작업이_취소_시각_기준으로_정리한다() {
    Ready ready = active();
    long paid = paidInvoice(ready);
    revokeOnly(ready);
    revokedAt(ready, daysFromNow(-3));
    assertThat(status(ready)).isEqualTo("ACTIVE");

    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("SUSPENDED");
    assertReceivedAsOf(paid, revokedAt(ready));
    assertThat(decisions(ready)).isZero();
  }

  @Test
  void 결과를_모르는_결제가_있으면_모두_미루고_확인되면_취소_시각_기준으로_이어서_처리한다() {
    Ready ready = active();
    long paid = paidInvoice(ready);
    long unknown = invoice(ready, "VERIFYING");

    revoke(ready);
    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(refunds(ready)).isZero();
    assertThat(latestConsentAgreed(ready)).isTrue();
    assertThat(decisions(ready)).isEqualTo(1);
    assertRefused(() -> reapprove(ready), "PAYMENT_UNCONFIRMED");

    jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED' WHERE id = ?", unknown);
    revokedAt(ready, daysFromNow(-2));
    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("SUSPENDED");
    assertReceivedAsOf(paid, revokedAt(ready));
    assertThat(invoiceStatus(unknown)).isEqualTo("CANCELLED");
    assertThat(decisions(ready)).isZero();
  }

  @Test
  void 해결되지_않은_승인_기록이_있는_결제도_보류로_보고_미룬다() {
    Ready ready = active();
    long paid = paidInvoice(ready);
    long failed = invoice(ready, "FAILED");
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, pg_order_id, idempotency_key, result, failure_reason,"
            + " attempted_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, ?,"
            + " CAST(gen_random_uuid() AS text), 'FAILED', 'UNKNOWN_CODE', ?)",
        failed,
        "HELD-" + failed,
        Timestamp.from(daysFromNow(-1)));

    revoke(ready);

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(refunds(ready)).isZero();
    assertThat(invoiceStatus(paid)).isEqualTo("PAID");
    assertThat(decisions(ready)).isEqualTo(1);
  }

  @Test
  void 해지한_뒤_다시_결제한_사무소는_옛_해지를_예약으로_보지_않고_정지하고_남은_기간을_접수한다() {
    Ready ready = active();
    long paid = paidInvoice(ready);
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        ready.subscriptionId(),
        Timestamp.from(daysFromNow(-12)),
        Timestamp.from(daysFromNow(-12)),
        ready.owner().membership().getId());
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, pg_order_id, idempotency_key, result, attempted_at,"
            + " resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, ?,"
            + " CAST(gen_random_uuid() AS text), 'SUCCESS', ?, ?)",
        paid,
        "AGAIN-" + paid,
        Timestamp.from(daysFromNow(-10)),
        Timestamp.from(daysFromNow(-10)));

    revoke(ready);

    assertThat(status(ready)).isEqualTo("SUSPENDED");
    assertReceivedAsOf(paid, revokedAt(ready));
    assertThat(refunds(ready)).isEqualTo(1);
  }

  @Test
  void 해지를_예약한_사무소는_정지도_접수도_하지_않고_경보로_두며_재승인하면_구독이_그대로다() {
    Ready ready = active();
    paidInvoice(ready);
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        ready.subscriptionId(),
        Timestamp.from(daysFromNow(-1)),
        Timestamp.from(daysFromNow(20)),
        ready.owner().membership().getId());

    revoke(ready);
    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(refunds(ready)).isZero();
    assertThat(decisions(ready)).isEqualTo(1);

    OpsOfficeReapproveResponse reapproved = reapprove(ready);
    assertThat(reapproved.subscriptionResumed()).isFalse();
    assertThat(reapproved.subscriptionStatus()).isEqualTo("ACTIVE");
    assertThat(decisions(ready)).isZero();
  }

  @Test
  void 취소_뒤에_시작한_이용_기간이_결제돼_있으면_자동으로_처리하지_않고_경보로_둔다() {
    Ready ready = active();
    revokeOnly(ready);
    revokedAt(ready, daysFromNow(-15));
    paidInvoice(ready);

    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(refunds(ready)).isZero();
    assertThat(decisions(ready)).isEqualTo(1);
  }

  @Test
  void 끝난_구독과_내부_시험_사무소는_정리_대상이_아니다() {
    Ready ended = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-2)), true, true);
    register(ended);
    Ready internal = active();
    paidInvoice(internal);
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'CLASSIFY', ?, '시험')",
        officeId(internal),
        fixtures.creatorOperator());

    revoke(ended);
    revoke(internal);
    jobs.runAll(Instant.now());

    assertThat(status(ended)).isEqualTo("ENDED");
    assertThat(status(internal)).isEqualTo("ACTIVE");
    assertThat(refunds(internal)).isZero();
    assertThat(decisions(ended)).isZero();
    assertThat(decisions(internal)).isZero();
  }

  @Test
  void 재승인하면_결제_전_상태로_돌아가고_카드_등록과_동의를_다시_거쳐야_결제된다() {
    Ready ready = active();
    paidInvoice(ready);
    revoke(ready);

    OpsOfficeReapproveResponse reapproved = reapprove(ready);

    assertThat(reapproved.registrationStatus()).isEqualTo("APPROVED");
    assertThat(reapproved.subscriptionStatus()).isEqualTo("PRE_PAYMENT");
    assertThat(reapproved.subscriptionResumed()).isTrue();
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT revoked_at, revocation_reason FROM office_registration WHERE id = ?",
                registrationId(ready)))
        .containsEntry("revoked_at", null)
        .containsEntry("revocation_reason", null);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reason FROM office_registration_status_history WHERE registration_id = ?"
                    + " AND from_status = 'REVOKED' AND to_status = 'APPROVED'",
                String.class,
                registrationId(ready)))
        .isEqualTo("소명 확인");
    assertThat(
            number(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'OFFICE_REAPPROVED'"
                    + " AND target_id = ?",
                officeId(ready)))
        .isEqualTo(1);
    assertRefused(() -> reapprove(ready), "NOT_REVOKED");

    assertBusiness(
        () -> payments.firstPayment(ready.owner().principal(), null),
        ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(restart(ready)).isEqualTo(ReapprovalRestart.CARD_AND_CONSENT);
    agree(ready);
    assertThat(restart(ready)).isEqualTo(ReapprovalRestart.CARD);
    assertBusiness(
        () -> payments.firstPayment(ready.owner().principal(), null),
        ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(current.current(ready.owner().principal()).readiness().hasBillingKey()).isFalse();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(paymentGateway.deletedBillingKeys()).isEmpty();
    assertThat(
            number(
                "SELECT count(*) FROM billing_customer WHERE office_id = ?"
                    + " AND billing_key_encrypted IS NOT NULL",
                officeId(ready)))
        .isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = ? WHERE office_id = ?",
        Timestamp.from(Instant.now()),
        officeId(ready));
    assertThat(current.current(ready.owner().principal()).readiness().hasBillingKey()).isTrue();
    assertThat(restart(ready)).isNull();
    payments.firstPayment(ready.owner().principal(), null);

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(refunds(ready)).isEqualTo(1);
  }

  @Test
  void 가입_무료_기간은_남은_시간만큼_이어지고_고정_종료_방식은_원래_종료일까지_이어진다() {
    long duration =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-60), daysFromNow(-31), null, "ACTIVE");
    long fixed = trialEvent(daysFromNow(60));
    Ready remaining = trial(duration, daysFromNow(40));
    Ready fixedEnd = trial(fixed, daysFromNow(60));
    Ready expired = trial(fixed, daysFromNow(60));
    for (Ready ready : new Ready[] {remaining, fixedEnd, expired}) {
      revokeOnly(ready);
      revokedAt(ready, daysFromNow(-4));
      suspensions.settleRevokedOffice(officeId(ready));
      assertThat(status(ready)).isEqualTo("SUSPENDED");
      assertThat(refunds(ready)).isZero();
    }
    jdbcTemplate.update(
        "UPDATE subscription SET trial_ends_at = ? WHERE id = ?",
        Timestamp.from(daysFromNow(-1)),
        expired.subscriptionId());

    assertThat(reapprove(remaining).subscriptionStatus()).isEqualTo("TRIAL");
    assertThat(reapprove(fixedEnd).subscriptionStatus()).isEqualTo("TRIAL");
    assertThat(reapprove(expired).subscriptionStatus()).isEqualTo("PRE_PAYMENT");

    assertThat(restart(remaining)).isEqualTo(ReapprovalRestart.CONSENT);
    assertThat(restart(fixedEnd)).isEqualTo(ReapprovalRestart.CONSENT);
    assertThat(restart(expired)).isEqualTo(ReapprovalRestart.CARD_AND_CONSENT);
    agree(remaining);
    assertThat(restart(remaining)).isNull();
    assertThat(Duration.between(daysFromNow(44), trialEnd(remaining)).abs())
        .isLessThan(Duration.ofMinutes(5));
    assertThat(Duration.between(daysFromNow(60), trialEnd(fixedEnd)).abs())
        .isLessThan(Duration.ofMinutes(5));
  }

  @Test
  void 삼십_일이_지나도_자동으로_끝내지_않고_경보로_두며_그_뒤의_재승인은_거절한다() {
    Ready ready = active();
    revokeOnly(ready);
    revokedAt(ready, daysFromNow(-31));

    jobs.runAll(Instant.now());
    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("SUSPENDED");
    assertThat(decisions(ready)).isEqualTo(1);
    assertRefused(() -> reapprove(ready), "RESUME_WINDOW_PASSED");
    assertThat(registrationStatus(ready)).isEqualTo("REVOKED");
  }

  @Test
  void 정리가_끝나기_전에는_재승인하지_않고_오래_남으면_경보로_알린다() {
    Ready ready = active();
    revokeOnly(ready);

    assertRefused(() -> reapprove(ready), "SETTLEMENT_PENDING");
    assertThat(decisions(ready)).isZero();
    revokedAt(ready, Instant.now().minus(20, ChronoUnit.MINUTES));
    assertThat(decisions(ready)).isEqualTo(1);

    suspensions.settleRevokedOffice(officeId(ready));
    assertThat(decisions(ready)).isZero();
    assertThat(reapprove(ready).subscriptionStatus()).isEqualTo("PRE_PAYMENT");
  }

  @Test
  void 인증이_취소된_동안_동의와_직접_결제를_거절하고_다시_취소하면_다시_정지한다() {
    Ready ended = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-2)), true, true);
    register(ended);
    revoke(ended);
    assertBusiness(
        () -> payments.retryPayment(ended.owner().principal()), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(number("SELECT count(*) FROM billing_invoice WHERE office_id = ?", officeId(ended)))
        .isZero();

    Ready ready = active();
    revokeOnly(ready);
    assertBusiness(
        () -> consents.record(ready.owner().principal(), consentRequest(), null),
        ErrorCode.FEATURE_NOT_OPEN);
    suspensions.settleRevokedOffice(officeId(ready));
    reapprove(ready);
    revoke(ready);
    assertThat(status(ready)).isEqualTo("SUSPENDED");
    assertThat(reapprove(ready).subscriptionStatus()).isEqualTo("PRE_PAYMENT");
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 끝난_구독은_인증이_취소돼도_삼십_일_동안_조회할_수_있고_쓰기는_막힌다() {
    Ready ended = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-2)), false, false);
    register(ended);
    Ready old = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-31)), false, false);
    register(old);
    Ready suspended = active();
    revoke(ended);
    revoke(old);
    revoke(suspended);

    AccessJudgement judged = access.judge(ended.owner().user().getId());
    assertThat(judged.accessCondition()).isEqualTo(AccessCondition.PAYMENT_OVERDUE);
    assertThat(judged.returnPeriodEndsAt()).isNotNull();
    assertThat(writes.restricted(officeId(ended))).isTrue();
    assertThat(access.judge(old.owner().user().getId()).accessCondition())
        .isEqualTo(AccessCondition.AUTH_REVOKED);
    assertThat(access.judge(suspended.owner().user().getId()).accessCondition())
        .isEqualTo(AccessCondition.AUTH_REVOKED);
  }

  private static SubscriptionPurchaseConsentRequest consentRequest() {
    Instant now = Instant.now();
    return new SubscriptionPurchaseConsentRequest(
        BillingFixtures.PURCHASE_TERMS_VERSION,
        SubscriptionPlan.SOLO,
        1,
        null,
        null,
        39_900L,
        39_900L,
        TimeRules.toDisplayOffset(now),
        TimeRules.toDisplayOffset(now.plus(30, ChronoUnit.DAYS)),
        TimeRules.toDisplayOffset(now.plus(30, ChronoUnit.DAYS)),
        true);
  }

  private ReapprovalRestart restart(Ready ready) {
    return current.current(ready.owner().principal()).readiness().reapprovalRestart();
  }

  private void agree(Ready ready) {
    fixtures.consent(
        ready.subscriptionId(),
        ready.owner().user().getId(),
        officeId(ready),
        39_900,
        3_627,
        39_900);
  }

  private void assertReceivedAsOf(long invoice, Instant revokedAt) {
    Map<String, Object> refund =
        jdbcTemplate.queryForMap("SELECT * FROM refund_request WHERE invoice_id = ?", invoice);
    Map<String, Object> period =
        jdbcTemplate.queryForMap("SELECT * FROM billing_invoice WHERE id = ?", invoice);
    Instant start = ((Timestamp) period.get("billing_period_start")).toInstant();
    Instant end = ((Timestamp) period.get("billing_period_end")).toInstant();
    long total = Duration.between(start, end).toSeconds();
    long remaining = Duration.between(revokedAt, end).toSeconds();
    assertThat(refund)
        .containsEntry("status", "RECEIVED")
        .containsEntry("reason_code", "AUTH_SUSPENSION")
        .containsEntry("remaining_period_seconds", remaining)
        .containsEntry("refund_amount", 39_900L * remaining / total);
  }

  private Ready active() {
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-10), daysFromNow(20)), true, true);
    register(ready);
    return ready;
  }

  private Ready trial(long event, Instant endsAt) {
    Ready ready =
        ready(seed -> seed.status("TRIAL").trial(event, daysFromNow(-20), endsAt), true, true);
    register(ready);
    return ready;
  }

  private long trialEvent(Instant fixedEnd) {
    return fixtures.trialEvent(
        "GENERAL", "FIXED_END", daysFromNow(-30), daysFromNow(30), fixedEnd, "ACTIVE");
  }

  private long paidInvoice(Ready ready) {
    return fixtures
        .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
        .period(daysFromNow(-10), daysFromNow(20))
        .insert();
  }

  private long invoice(Ready ready, String status) {
    return fixtures
        .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
        .status(status)
        .period(daysFromNow(20), daysFromNow(50))
        .insert();
  }

  private void register(Ready ready) {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address,"
            + " applicant_registration_relation, reviewed_at, resulting_office_id)"
            + " VALUES (?, 'APPROVED', 'INDIVIDUAL', '합성', ?, ?, '합성', '합성', '00000000000',"
            + " '합성', '대표', ?, ?)",
        ready.owner().user().getId(),
        "SETTLEMENT-" + officeId(ready),
        "%010d".formatted(officeId(ready)),
        Timestamp.from(daysFromNow(-120)),
        officeId(ready));
  }

  private void revoke(Ready ready) {
    revocations.revoke(
        fixtures.creatorOperator(), officeId(ready), new OpsOfficeRevokeRequest("시험"));
  }

  private void revokeOnly(Ready ready) {
    registrations.revokeOffice(
        fixtures.creatorOperator(), officeId(ready), new OpsOfficeRevokeRequest("시험"));
  }

  private OpsOfficeReapproveResponse reapprove(Ready ready) {
    return revocations.reapprove(
        fixtures.creatorOperator(), officeId(ready), new OpsOfficeReapproveRequest("소명 확인"));
  }

  private void revokedAt(Ready ready, Instant at) {
    jdbcTemplate.update(
        "UPDATE office_registration SET revoked_at = ? WHERE id = ?",
        Timestamp.from(at),
        registrationId(ready));
    jdbcTemplate.update(
        "UPDATE office_registration_status_history SET created_at = ? WHERE to_status = 'REVOKED'"
            + " AND registration_id = ?",
        Timestamp.from(at),
        registrationId(ready));
  }

  private Instant revokedAt(Ready ready) {
    return time("SELECT revoked_at FROM office_registration WHERE id = ?", registrationId(ready));
  }

  private Instant trialEnd(Ready ready) {
    return time("SELECT trial_ends_at FROM subscription WHERE id = ?", ready.subscriptionId());
  }

  private Instant time(String sql, long id) {
    return jdbcTemplate.queryForObject(sql, Timestamp.class, id).toInstant();
  }

  private long registrationId(Ready ready) {
    return number(
        "SELECT id FROM office_registration WHERE resulting_office_id = ?", officeId(ready));
  }

  private String registrationStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM office_registration WHERE id = ?", String.class, registrationId(ready));
  }

  private long decisions(Ready ready) {
    alerts.scan(Instant.now());
    return number(
        "SELECT count(*) FROM incident_log WHERE status = 'DETECTED' AND title LIKE ?",
        "%OFFICE_REVOKED_DECISION_NEEDED:office:" + officeId(ready));
  }

  private boolean latestConsentAgreed(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT agreed FROM subscription_purchase_consent WHERE subscription_id = ?"
            + " ORDER BY id DESC LIMIT 1",
        Boolean.class,
        ready.subscriptionId());
  }

  private String notices(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT string_agg(message, ' | ') FROM notification WHERE recipient_user_id = ?"
            + " AND notification_type = 'OFFICE_REVIEW'",
        String.class,
        ready.owner().user().getId());
  }

  private long refunds(Ready ready) {
    return number("SELECT count(*) FROM refund_request WHERE office_id = ?", officeId(ready));
  }

  private String invoiceStatus(long invoice) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoice);
  }

  private String status(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private static long officeId(Ready ready) {
    return ready.owner().office().getId();
  }

  private long number(String sql, Object argument) {
    return jdbcTemplate.queryForObject(sql, Long.class, argument);
  }

  private static void assertBusiness(ThrowingCallable operation, ErrorCode code) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
  }

  private static void assertRefused(ThrowingCallable operation, String reason) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class,
            failure -> {
              assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION);
              assertThat(failure.getDetails()).containsEntry("reason", reason);
            });
  }
}
