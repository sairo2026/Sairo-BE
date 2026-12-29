package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.service.BillingNoticeComposer.BillingNotice;
import com.sairo.be.domain.billing.service.BillingNoticeFacts.PaymentContext;
import com.sairo.be.domain.legal.service.CompanyMailIdentity;
import com.sairo.be.global.config.CompanyProperties;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeDirectory;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 구독·결제 사건을 대표 알림함에 남긴다. 문구는 BillingNoticeTemplate을 BillingNoticeComposer로 채운 것이고 알림함 문구는 템플릿의
 * inAppText, 없으면 제목에서 머리표를 뺀 문장이다. 호출한 트랜잭션 안에서 남기고 외부 전달은 커밋 뒤 NotificationPublisher가 맡는다. 중복 발송은
 * 호출 지점이 막는다(상태 전이는 한 번만 일어나고, 무료 종료 안내는 system_job_run 키, 결제 실패는 청구서의 첫 실패 시도에서만 부른다).
 */
@Profile("!migrate")
@Component
public class BillingNoticeDispatcher {

  static final String TITLE_PREFIX = "[사이로] ";
  private static final DateTimeFormatter DATE_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  private final NotificationPublisher publisher;
  private final OfficeDirectory officeDirectory;
  private final BillingNoticeFacts facts;
  private final CompanyProperties company;
  private CompanyMailIdentity mailIdentity;

  public BillingNoticeDispatcher(
      NotificationPublisher publisher,
      OfficeDirectory officeDirectory,
      BillingNoticeFacts facts,
      CompanyProperties company) {
    this.publisher = publisher;
    this.officeDirectory = officeDirectory;
    this.facts = facts;
    this.company = company;
  }

  @Autowired(required = false)
  void setMailIdentity(CompanyMailIdentity mailIdentity) {
    this.mailIdentity = mailIdentity;
  }

  /** 유료 이용 계약 확정(또는 첫 유료 계약 신청 접수) 안내(PLAN_CHANGED)다. 계약 확정 때 서버가 저장한 값과 문구를 그대로 쓴다. */
  public List<Long> contractConfirmed(
      Long officeId,
      boolean requestOnly,
      String planName,
      int memberLimit,
      long monthlyAmount,
      long vatAmount,
      Instant firstChargeEligibleAt,
      String termsVersion,
      String statement) {
    Map<String, String> values = base(officeId);
    values.put("요금제", planName);
    values.put("정원", String.valueOf(memberLimit));
    values.put("금액", String.format("%,d", monthlyAmount));
    values.put("부가세", String.format("%,d", vatAmount));
    values.put("첫 결제 가능 일시", format(firstChargeEligibleAt));
    values.put("약관 버전", termsVersion);
    values.put("계약 확인 문구", statement);
    return send(
        officeId,
        "PLAN_CHANGED",
        requestOnly
            ? BillingNoticeTemplate.PURCHASE_REQUESTED
            : BillingNoticeTemplate.CONTRACT_CONFIRMED,
        values);
  }

  /** 출시 무료 이용 시작 안내(TRIAL_ENDING)다. */
  public List<Long> freePeriodStarted(
      Long officeId,
      String planCode,
      int memberLimit,
      long normalMonthlyAmount,
      Instant startsAt,
      Instant endsAt) {
    Map<String, String> values = base(officeId);
    values.put("요금제", facts.planDisplayName(planCode).orElse(null));
    values.put("정원", String.valueOf(memberLimit));
    values.put("정상 금액", String.format("%,d", normalMonthlyAmount));
    values.put("무료 시작 일시", format(startsAt));
    values.put("무료 종료 일시", format(endsAt));
    return send(officeId, "TRIAL_ENDING", BillingNoticeTemplate.FREE_PERIOD_STARTED, values);
  }

  /** 결제 성공 안내(PAYMENT)다. 첫 결제인지 갱신인지, 계약·혜택·결제수단은 DB의 확정 값으로 정한다. */
  public List<Long> paymentSucceeded(
      Long officeId,
      Long subscriptionId,
      Long invoiceId,
      long amount,
      Instant periodStart,
      Instant periodEnd) {
    PaymentContext context = facts.payment(officeId, subscriptionId, invoiceId);
    Map<String, String> values = base(officeId);
    values.put("금액", String.format("%,d", amount));
    values.put("요금제", context.planName());
    values.put("정원", context.memberLimit() == null ? null : String.valueOf(context.memberLimit()));
    values.put("이용 시작 일시", format(periodStart));
    values.put("이용 종료 일시", format(periodEnd));
    values.put("카드사", context.cardIssuer());
    values.put("끝4자리", context.cardLast4());
    boolean promotion = context.freeEndsAt() != null;
    if (promotion) {
      values.put("무료 종료 일시", format(context.freeEndsAt()));
      if (!context.renewalStopped()) {
        values.put("정상 금액", String.format("%,d", context.normalMonthlyAmount()));
      }
    } else if (!context.cancellationScheduled() && !context.renewalStopped()) {
      values.put("다음 결제일", format(periodEnd));
    }
    return send(
        officeId,
        "PAYMENT",
        context.firstPayment()
            ? BillingNoticeTemplate.PAYMENT_SUCCEEDED_FIRST
            : BillingNoticeTemplate.PAYMENT_SUCCEEDED_RENEWAL,
        values);
  }

  /** 결제 결과를 아직 확인하지 못한 안내(PAYMENT)다. */
  public List<Long> paymentResultPending(Long officeId, long amount) {
    Map<String, String> values = base(officeId);
    values.put("금액", String.format("%,d", amount));
    return send(officeId, "PAYMENT", BillingNoticeTemplate.PAYMENT_RESULT_PENDING, values);
  }

  /** 정상 월 요금 전환 동의 완료 안내(PLAN_CHANGED)다. */
  public List<Long> launchRenewalConsentRecorded(Long officeId, Instant effectiveAt, long amount) {
    Map<String, String> values = base(officeId);
    values.put("결제 예정일", format(effectiveAt));
    values.put("금액", String.format("%,d", amount));
    return send(
        officeId, "PLAN_CHANGED", BillingNoticeTemplate.LAUNCH_RENEWAL_CONSENT_RECORDED, values);
  }

  /** 무료 이용 종료 안내(TRIAL_ENDING)다. remainingLabel은 "7일" 같은 남은 기간이다. */
  public List<Long> trialEnding(Long officeId, Instant trialEndsAt, String remainingLabel) {
    Map<String, String> values = base(officeId);
    values.put("남은 기간", remainingLabel);
    values.put("무료 종료 일시", format(trialEndsAt));
    return send(officeId, "TRIAL_ENDING", BillingNoticeTemplate.TRIAL_ENDING, values);
  }

  /** 출시 무료 이용권의 종료 안내(TRIAL_ENDING)다. 자동 결제나 자동 전환이 없다는 문구를 쓴다. */
  public List<Long> launchTrialEnding(Long officeId, Instant freeEndsAt, String remainingLabel) {
    Map<String, String> values = base(officeId);
    values.put("남은 기간", remainingLabel);
    values.put("무료 종료 일시", format(freeEndsAt));
    return send(officeId, "TRIAL_ENDING", BillingNoticeTemplate.LAUNCH_TRIAL_ENDING, values);
  }

  /** 무료 종료 뒤 결제 준비가 안 돼 결제 전 상태로 바뀐 안내(PAYMENT)다. */
  public List<Long> prePaymentStarted(Long officeId, Instant prePaymentEndsAt) {
    Map<String, String> values = base(officeId);
    values.put("결제 전 상태 종료 일시", format(prePaymentEndsAt));
    return send(officeId, "PAYMENT", BillingNoticeTemplate.TRIAL_ENDED_PAYMENT_NEEDED, values);
  }

  /** 정기 결제 실패 안내(PAYMENT)다. */
  public List<Long> paymentFailed(Long officeId, long amount, String failureLabel) {
    Map<String, String> values = base(officeId);
    values.put("금액", String.format("%,d", amount));
    values.put("실패 사유", failureLabel);
    return send(officeId, "PAYMENT", BillingNoticeTemplate.PAYMENT_FAILED, values);
  }

  /** 미납으로 업무 입력 제한이 시작된 안내(PAYMENT)다. */
  public List<Long> suspensionStarted(Long officeId, Instant restrictedAt, Instant endsAt) {
    Map<String, String> values = base(officeId);
    values.put("제한 시작 일시", format(restrictedAt));
    values.put("종료 예정 일시", format(endsAt));
    return send(officeId, "PAYMENT", BillingNoticeTemplate.SUSPENSION_STARTED, values);
  }

  /** 미납으로 구독이 끝난 안내(PAYMENT)다. */
  public List<Long> endedUnpaid(Long officeId, Instant endedAt, Instant returnEndsAt) {
    Map<String, String> values = base(officeId);
    values.put("종료 예정 일시", format(endedAt));
    values.put("반환 기간 종료 일시", format(returnEndsAt));
    return send(officeId, "PAYMENT", BillingNoticeTemplate.SUBSCRIPTION_ENDED_UNPAID, values);
  }

  /** 자동 갱신 결제 사전 안내(PAYMENT, 결제 7일 전)다. 카드 정보가 없으면 그 문장은 빠진다. */
  public List<Long> paymentUpcoming(
      Long officeId, Instant chargeAt, long amount, int members, String cardIssuer, String last4) {
    Map<String, String> values = base(officeId);
    values.put("결제 예정일", format(chargeAt));
    values.put("금액", String.format("%,d", amount));
    values.put("인원", String.valueOf(members));
    if (cardIssuer != null) {
      values.put("카드사", cardIssuer);
    }
    if (last4 != null) {
      values.put("끝4자리", last4);
    }
    return send(officeId, "PAYMENT", BillingNoticeTemplate.PAYMENT_UPCOMING, values);
  }

  public List<Long> paymentUpcomingFlatRate(
      Long officeId,
      Instant chargeAt,
      long amount,
      String planName,
      int memberLimit,
      String cardIssuer,
      String last4) {
    Map<String, String> values = base(officeId);
    values.put("결제 예정일", format(chargeAt));
    values.put("금액", String.format("%,d", amount));
    values.put("요금제", planName);
    values.put("정원", String.valueOf(memberLimit));
    if (cardIssuer != null) {
      values.put("카드사", cardIssuer);
    }
    if (last4 != null) {
      values.put("끝4자리", last4);
    }
    return send(officeId, "PAYMENT", BillingNoticeTemplate.PAYMENT_UPCOMING_FLAT_RATE, values);
  }

  /** 가격 변경 안내와 응답 기한 재안내(PLAN_CHANGED)다. 인상은 동의가 필요한 문구, 인하·동일은 안내만 하는 문구다. */
  public List<Long> priceChange(
      Long officeId,
      boolean increase,
      Instant effectiveAt,
      long currentAmount,
      long newAmount,
      int members,
      Instant appliesFrom,
      Instant responseDueAt) {
    Map<String, String> values = base(officeId);
    values.put("효력 일시", format(effectiveAt));
    values.put("현재 금액", String.format("%,d", currentAmount));
    values.put("새 금액", String.format("%,d", newAmount));
    values.put("인원", String.valueOf(members));
    values.put("적용 청구 기간 시작 일시", format(appliesFrom));
    values.put("응답 기한", format(responseDueAt));
    return send(
        officeId,
        "PLAN_CHANGED",
        increase
            ? BillingNoticeTemplate.PRICE_INCREASE
            : BillingNoticeTemplate.PRICE_DECREASE_OR_SAME,
        values);
  }

  /** 시작 고객 가격 보장 종료 45일 전 안내(PLAN_CHANGED)다. */
  public List<Long> guaranteeEnding(
      Long officeId, Instant guaranteeEndsAt, long standardAmount, int members) {
    Map<String, String> values = base(officeId);
    values.put("보장 종료 일시", format(guaranteeEndsAt));
    values.put("새 금액", String.format("%,d", standardAmount));
    values.put("인원", String.valueOf(members));
    return send(
        officeId, "PLAN_CHANGED", BillingNoticeTemplate.START_CUSTOMER_GUARANTEE_ENDING, values);
  }

  /** 해지 예약 완료 안내(PLAN_CHANGED)다. */
  public List<Long> cancellationScheduled(Long officeId, Instant endsAt) {
    Map<String, String> values = base(officeId);
    values.put("종료 예정 일시", format(endsAt));
    return send(officeId, "PLAN_CHANGED", BillingNoticeTemplate.CANCELLATION_SCHEDULED, values);
  }

  /** 환불 신청 접수 안내(PAYMENT)다. */
  public List<Long> refundReceived(Long officeId, Instant receivedAt, boolean legalWithdrawal) {
    Map<String, String> values = base(officeId);
    values.put("접수 시각", format(receivedAt));
    BillingNoticeTemplate template =
        legalWithdrawal
            ? BillingNoticeTemplate.LEGAL_WITHDRAWAL_RECEIVED
            : BillingNoticeTemplate.REFUND_RECEIVED;
    return send(officeId, "PAYMENT", template, values);
  }

  /** 환불 승인 안내(PAYMENT)다. */
  public List<Long> refundApproved(Long officeId, long amount, String basis) {
    Map<String, String> values = base(officeId);
    values.put("환불 금액", String.format("%,d", amount));
    values.put("계산 근거", basis);
    return send(officeId, "PAYMENT", BillingNoticeTemplate.REFUND_APPROVED, values);
  }

  /** 환불 거절 안내(PAYMENT)다. */
  public List<Long> refundRejected(Long officeId, String reason) {
    Map<String, String> values = base(officeId);
    values.put("사유", reason);
    return send(officeId, "PAYMENT", BillingNoticeTemplate.REFUND_REJECTED, values);
  }

  /** 환불 완료 안내(PAYMENT)다. */
  public List<Long> refundCompleted(Long officeId, long amount) {
    Map<String, String> values = base(officeId);
    values.put("환불 금액", String.format("%,d", amount));
    return send(officeId, "PAYMENT", BillingNoticeTemplate.REFUND_COMPLETED, values);
  }

  /** 환불 처리 실패 안내(PAYMENT)다. */
  public List<Long> refundFailed(Long officeId) {
    return send(officeId, "PAYMENT", BillingNoticeTemplate.REFUND_FAILED, base(officeId));
  }

  /** 사무소 인증 중단 안내(OFFICE_REVIEW)다. 재개 기한을 알면 마지막 문장이 들어간다. */
  public List<Long> authSuspended(Long officeId, Long registrationId, Instant resumeDeadline) {
    Map<String, String> values = base(officeId);
    if (resumeDeadline != null) {
      values.put("재개 기한", format(resumeDeadline));
    }
    BillingNotice notice =
        BillingNoticeComposer.compose(BillingNoticeTemplate.AUTH_SUSPENDED, values);
    String inApp = notice.inAppText() != null ? notice.inAppText() : notice.body();
    return publisher.publishToOwners(
        officeId,
        notice(
            officeId,
            "OFFICE_REVIEW",
            inApp,
            "OFFICE_REGISTRATION",
            registrationId,
            BillingNoticeTemplate.AUTH_SUSPENDED,
            notice));
  }

  /** 사무소 인증 중단 해제 안내(OFFICE_REVIEW)다. */
  public List<Long> authResumed(Long officeId, Long registrationId) {
    return sendOfficeReview(
        officeId, registrationId, BillingNoticeTemplate.AUTH_RESUMED, base(officeId));
  }

  /** 인증 중단이 재개 기한까지 이어져 구독이 끝난 안내(OFFICE_REVIEW)다. */
  public List<Long> authSuspensionExpired(
      Long officeId, Long registrationId, Instant endedAt, Instant returnEndsAt) {
    Map<String, String> values = base(officeId);
    values.put("종료 예정 일시", format(endedAt));
    values.put("반환 기간 종료 일시", format(returnEndsAt));
    return sendOfficeReview(
        officeId, registrationId, BillingNoticeTemplate.AUTH_SUSPENSION_EXPIRED, values);
  }

  /** 무료 이용 뒤 첫 결제가 실패해 체험이 끝난 안내(PAYMENT)다. */
  public List<Long> trialEndedPaymentFailed(
      Long officeId, Instant returnEndsAt, String failureLabel) {
    Map<String, String> values = base(officeId);
    values.put("반환 기간 종료 일시", format(returnEndsAt));
    values.put("실패 사유", failureLabel);
    return send(officeId, "PAYMENT", BillingNoticeTemplate.TRIAL_ENDED_PAYMENT_FAILED, values);
  }

  /** 해지 예약 취소 안내(PLAN_CHANGED)다. */
  public List<Long> cancellationRevoked(Long officeId, Long subscriptionId) {
    return send(
        officeId,
        "PLAN_CHANGED",
        facts.renewalStopped(subscriptionId)
            ? BillingNoticeTemplate.CANCELLATION_REVOKED_RENEWAL_STOPPED
            : BillingNoticeTemplate.CANCELLATION_REVOKED,
        base(officeId));
  }

  /** 갱신 7일 전에 유효한 구매 동의가 없을 때 일반 갱신 안내 대신 보내는 동의 요청(PLAN_CHANGED)이다. */
  public List<Long> purchaseConsentNeededBeforeRenewal(Long officeId, Instant chargeAt) {
    Map<String, String> values = base(officeId);
    values.put("결제 예정일", format(chargeAt));
    return send(
        officeId,
        "PLAN_CHANGED",
        BillingNoticeTemplate.PURCHASE_CONSENT_NEEDED_BEFORE_RENEWAL,
        values);
  }

  /** 갱신 7일 전에 사용할 결제수단이 없을 때 결제 예정 안내 대신 보내는 결제수단 등록 안내(PAYMENT)다. */
  public List<Long> paymentMethodNeededBeforeRenewal(Long officeId, Instant chargeAt) {
    Map<String, String> values = base(officeId);
    values.put("결제 예정일", format(chargeAt));
    return send(
        officeId, "PAYMENT", BillingNoticeTemplate.PAYMENT_METHOD_NEEDED_BEFORE_RENEWAL, values);
  }

  /** 출시 프로모션 첫 결제가 전액 환불되어 구독과 무료 혜택이 종료된 안내(PAYMENT)다. */
  public List<Long> subscriptionEndedByFullRefund(Long officeId) {
    return send(
        officeId,
        "PAYMENT",
        BillingNoticeTemplate.SUBSCRIPTION_ENDED_BY_FULL_REFUND,
        base(officeId));
  }

  /** 갱신 시점에 유효한 구매 동의가 없어 청구서를 만들지 못하고 미납유예로 들어간 안내(PAYMENT)다. */
  public List<Long> renewalNotProcessedNoConsent(Long officeId) {
    return send(
        officeId,
        "PAYMENT",
        BillingNoticeTemplate.RENEWAL_NOT_PROCESSED_NO_CONSENT,
        base(officeId));
  }

  public List<Long> launchRenewalConsent(
      Long officeId, Instant effectiveAt, long amount, String cardLast4) {
    Map<String, String> values = base(officeId);
    values.put("결제 예정일", format(effectiveAt));
    values.put("무료 이용료", "0");
    values.put("금액", String.format("%,d", amount));
    values.put(
        "결제수단",
        BillingCustomer.fullLastFour(cardLast4) != null
            ? "등록된 카드(끝 4자리 " + cardLast4 + ")"
            : "구독 화면에서 확인할 수 있습니다");
    return send(officeId, "PLAN_CHANGED", BillingNoticeTemplate.LAUNCH_RENEWAL_CONSENT, values);
  }

  public List<Long> launchRenewalEnded(Long officeId) {
    return send(officeId, "PAYMENT", BillingNoticeTemplate.LAUNCH_RENEWAL_ENDED, base(officeId));
  }

  /** 대표 이전으로 구매 동의가 철회된 뒤 새 대표에게 다시 동의를 요청하는 안내(PLAN_CHANGED)다. */
  public List<Long> purchaseConsentReconfirm(Long officeId) {
    return send(
        officeId, "PLAN_CHANGED", BillingNoticeTemplate.PURCHASE_CONSENT_RECONFIRM, base(officeId));
  }

  private List<Long> sendOfficeReview(
      Long officeId,
      Long registrationId,
      BillingNoticeTemplate template,
      Map<String, String> values) {
    if (registrationId == null) {
      return List.of();
    }
    BillingNotice notice = BillingNoticeComposer.compose(template, values);
    String inApp = notice.inAppText() != null ? notice.inAppText() : inAppTitle(notice.title());
    return publisher.publishToOwners(
        officeId,
        notice(
            officeId,
            "OFFICE_REVIEW",
            inApp,
            "OFFICE_REGISTRATION",
            registrationId,
            template,
            notice));
  }

  private List<Long> send(
      Long officeId, String type, BillingNoticeTemplate template, Map<String, String> values) {
    BillingNotice notice = BillingNoticeComposer.compose(template, values);
    String message = notice.inAppText() != null ? notice.inAppText() : inAppTitle(notice.title());
    return publisher.publishToOwners(
        officeId, notice(officeId, type, message, "SUBSCRIPTION", null, template, notice));
  }

  private static Notice notice(
      Long officeId,
      String type,
      String message,
      String targetType,
      Long targetId,
      BillingNoticeTemplate template,
      BillingNotice composed) {
    return new Notice(
        officeId,
        null,
        type,
        message,
        targetType,
        targetId,
        template.name(),
        composed.title(),
        composed.emailBody());
  }

  static String inAppTitle(String title) {
    return title.startsWith(TITLE_PREFIX) ? title.substring(TITLE_PREFIX.length()) : title;
  }

  private Map<String, String> base(Long officeId) {
    Map<String, String> values = new HashMap<>();
    officeDirectory
        .find(officeId)
        .ifPresent(
            office -> {
              if (office.name() != null) {
                values.put("사무소명", office.name());
              }
            });
    Optional<String> sender =
        mailIdentity != null
            ? mailIdentity.senderLine()
            : CompanyMailIdentity.fromProperties(company);
    sender.ifPresent(line -> values.put("발신자 정보", line));
    return values;
  }

  private static String format(Instant instant) {
    return instant == null ? null : TimeRules.toDisplay(instant).format(DATE_TIME);
  }
}
