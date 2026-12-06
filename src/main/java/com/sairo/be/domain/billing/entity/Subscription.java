package com.sairo.be.domain.billing.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "subscription")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Subscription {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "office_id", nullable = false, updatable = false)
  private Long officeId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 12)
  private SubscriptionPlan plan;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private SubscriptionStatus status;

  @Column(name = "trial_started_at")
  private Instant trialStartedAt;

  @Column(name = "trial_ends_at")
  private Instant trialEndsAt;

  @Column(name = "trial_event_id")
  private Long trialEventId;

  @Column(name = "promotion_campaign_id")
  private Long promotionCampaignId;

  @Column(name = "current_period_start")
  private Instant currentPeriodStart;

  @Column(name = "current_period_end")
  private Instant currentPeriodEnd;

  @Column(name = "cycle_anchor_at")
  private Instant cycleAnchorAt;

  @Column(name = "past_due_since")
  private Instant pastDueSince;

  @Column(name = "suspended_at")
  private Instant suspendedAt;

  @Column(name = "trial_remaining_seconds")
  private Long trialRemainingSeconds;

  @Column(name = "ended_at")
  private Instant endedAt;

  @Column(name = "first_billing_scheduled_at")
  private Instant firstBillingScheduledAt;

  @Column(name = "pre_payment_since")
  private Instant prePaymentSince;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Version
  @Column(nullable = false)
  private Long version = 1L;

  public static Subscription startTrial(
      Long officeId, SubscriptionPlan plan, Instant startedAt, Instant endsAt, Long trialEventId) {
    Subscription subscription = new Subscription();
    subscription.officeId = officeId;
    subscription.plan = plan;
    subscription.applyTrial(startedAt, endsAt, trialEventId);
    return subscription;
  }

  public static Subscription startPrePayment(
      Long officeId, SubscriptionPlan plan, Instant prePaymentSince) {
    Subscription subscription = new Subscription();
    subscription.officeId = officeId;
    subscription.plan = plan;
    subscription.status = SubscriptionStatus.PRE_PAYMENT;
    subscription.prePaymentSince = prePaymentSince;
    return subscription;
  }

  public void applyTrial(Instant startedAt, Instant endsAt, Long trialEventId) {
    this.status = SubscriptionStatus.TRIAL;
    this.trialStartedAt = startedAt;
    this.trialEndsAt = endsAt;
    this.trialEventId = trialEventId;
    this.promotionCampaignId = null;
    this.firstBillingScheduledAt = endsAt;
    this.prePaymentSince = null;
  }

  public void applyPromotionTrial(Instant startedAt, Instant endsAt, Long campaignId) {
    applyTrial(startedAt, endsAt, null);
    this.promotionCampaignId = campaignId;
  }

  public void extendTrial(Instant endsAt, Long trialEventId) {
    this.trialEndsAt = endsAt;
    this.trialEventId = trialEventId;
    this.firstBillingScheduledAt = endsAt;
  }

  public void activate(Instant periodStart, Instant periodEnd, Instant anchor) {
    this.status = SubscriptionStatus.ACTIVE;
    this.currentPeriodStart = periodStart;
    this.currentPeriodEnd = periodEnd;
    if (anchor != null) {
      this.cycleAnchorAt = anchor;
    }
    this.pastDueSince = null;
    this.endedAt = null;
    this.prePaymentSince = null;
  }

  /**
   * 출시 유료 프로모션 첫 할인 결제 성공 뒤 무료 개월이 끝날 때까지 이용 기간을 이어 붙인다. 갱신 청구는 이 기간 끝부터 시작하므로 무료 개월에는 청구서가 생기지
   * 않는다. 청구 기준 시각(cycle anchor)은 첫 결제 시각 그대로 둔다.
   */
  public void extendPaidAccessThrough(Instant freePeriodEndsAt) {
    if (this.status != SubscriptionStatus.ACTIVE
        || this.currentPeriodEnd == null
        || freePeriodEndsAt.isBefore(this.currentPeriodEnd)) {
      throw new IllegalStateException("promotion free period must follow the paid period");
    }
    this.currentPeriodEnd = freePeriodEndsAt;
  }

  public void startPastDue(Instant since) {
    this.status = SubscriptionStatus.PAST_DUE_GRACE;
    this.pastDueSince = since;
  }

  public void restrictPastDue() {
    this.status = SubscriptionStatus.PAST_DUE_RESTRICTED;
  }

  public void end(Instant endedAt) {
    this.status = SubscriptionStatus.ENDED;
    this.endedAt = endedAt;
    this.pastDueSince = null;
  }

  public void suspend(Instant now, Long remainingTrialSeconds) {
    this.status = SubscriptionStatus.SUSPENDED;
    this.suspendedAt = now;
    this.trialRemainingSeconds = remainingTrialSeconds;
  }

  public void resumeTrial(Instant newTrialEnd) {
    this.status = SubscriptionStatus.TRIAL;
    this.trialEndsAt = newTrialEnd;
    this.firstBillingScheduledAt = newTrialEnd;
    this.suspendedAt = null;
    this.trialRemainingSeconds = null;
    this.prePaymentSince = null;
  }

  public void resumeToPrePayment(Instant since) {
    this.status = SubscriptionStatus.PRE_PAYMENT;
    this.prePaymentSince = since;
    this.suspendedAt = null;
    this.trialRemainingSeconds = null;
  }

  public void enterPrePayment(Instant since) {
    this.status = SubscriptionStatus.PRE_PAYMENT;
    this.prePaymentSince = since;
  }

  public void markEventRecorded(Instant now) {
    this.updatedAt = now;
  }

  @PrePersist
  void onCreate() {
    Instant now = Instant.now();
    createdAt = now;
    updatedAt = now;
  }

  @PreUpdate
  void onUpdate() {
    updatedAt = Instant.now();
  }
}
