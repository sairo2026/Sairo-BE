package com.sairo.be.domain.billing.service;

import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.LocalDate;

/** Determines the launch benefit from verified office eligibility and service availability. */
public final class LaunchPromotionPolicy {

  private static final LocalDate GENERAL_START = LocalDate.of(2026, 12, 7);
  private static final LocalDate GENERAL_END = LocalDate.of(2027, 3, 31);

  private LaunchPromotionPolicy() {}

  public static GeneralWindow generalWindow() {
    return new GeneralWindow(GENERAL_START, GENERAL_END, "Asia/Seoul", Offer.GENERAL.freeMonths());
  }

  /**
   * A null join time means no verified office join. A null availability time keeps an eligible
   * offer pending. The caller supplies any verified legacy end again when availability is known.
   */
  public static Decision evaluate(
      Instant verifiedOfficeJoinedAt,
      boolean verifiedInterview,
      boolean verifiedOutreach,
      Instant serviceAvailableAt,
      Instant verifiedLegacyEndsAt) {
    Offer offer = selectOffer(verifiedOfficeJoinedAt, verifiedInterview, verifiedOutreach);
    if (offer == Offer.NONE) {
      return new Decision(offer, null, verifiedLegacyEndsAt);
    }
    if (serviceAvailableAt == null) {
      return new Decision(offer, null, null);
    }

    Instant startsAt =
        verifiedOfficeJoinedAt.isAfter(serviceAvailableAt)
            ? verifiedOfficeJoinedAt
            : serviceAvailableAt;
    Instant endsAt = BillingPeriods.boundary(startsAt, offer.freeMonths());
    if (verifiedLegacyEndsAt != null && verifiedLegacyEndsAt.isAfter(endsAt)) {
      endsAt = verifiedLegacyEndsAt;
    }
    return new Decision(offer, startsAt, endsAt);
  }

  private static Offer selectOffer(
      Instant verifiedOfficeJoinedAt, boolean verifiedInterview, boolean verifiedOutreach) {
    if (verifiedOfficeJoinedAt == null) {
      return Offer.NONE;
    }
    if (verifiedInterview) {
      return Offer.INTERVIEW;
    }
    if (verifiedOutreach) {
      return Offer.OUTREACH;
    }

    LocalDate joinedDate = TimeRules.displayDate(verifiedOfficeJoinedAt);
    return joinedDate.isBefore(GENERAL_START) || joinedDate.isAfter(GENERAL_END)
        ? Offer.NONE
        : Offer.GENERAL;
  }

  public enum Offer {
    NONE(0),
    GENERAL(3),
    OUTREACH(3),
    INTERVIEW(6);

    private final int freeMonths;

    Offer(int freeMonths) {
      this.freeMonths = freeMonths;
    }

    public int freeMonths() {
      return freeMonths;
    }
  }

  /** The exclusive end includes the legacy floor once the launch offer starts. */
  public record Decision(Offer offer, Instant startsAt, Instant endsAt) {
    public boolean awaitingAvailability() {
      return offer != Offer.NONE && startsAt == null;
    }
  }

  public record GeneralWindow(
      LocalDate joinedFrom, LocalDate joinedThrough, String timeZone, int freeCalendarMonths) {}
}
