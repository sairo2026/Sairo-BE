package com.sairo.be.domain.billing.service;

import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.LocalDate;

/** Determines the launch benefit from verified office eligibility and service availability. */
public final class LaunchPromotionPolicy {

  private LaunchPromotionPolicy() {}

  /**
   * A null join time means no verified office join. A null availability time keeps an eligible
   * offer pending. The caller supplies any verified legacy end again when availability is known.
   */
  public static Decision evaluate(
      GeneralWindow generalWindow,
      Instant verifiedOfficeJoinedAt,
      boolean verifiedInterview,
      boolean verifiedOutreach,
      Instant serviceAvailableAt,
      Instant verifiedLegacyEndsAt) {
    Offer offer =
        selectOffer(generalWindow, verifiedOfficeJoinedAt, verifiedInterview, verifiedOutreach);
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
    int freeMonths =
        offer == Offer.GENERAL ? generalWindow.freeCalendarMonths() : offer.freeMonths();
    Instant endsAt = BillingPeriods.boundary(startsAt, freeMonths);
    if (verifiedLegacyEndsAt != null && verifiedLegacyEndsAt.isAfter(endsAt)) {
      endsAt = verifiedLegacyEndsAt;
    }
    return new Decision(offer, startsAt, endsAt);
  }

  private static Offer selectOffer(
      GeneralWindow generalWindow,
      Instant verifiedOfficeJoinedAt,
      boolean verifiedInterview,
      boolean verifiedOutreach) {
    if (verifiedOfficeJoinedAt == null) {
      return Offer.NONE;
    }
    Offer special =
        verifiedInterview ? Offer.INTERVIEW : verifiedOutreach ? Offer.OUTREACH : Offer.NONE;
    if (generalWindow == null) {
      return special;
    }
    LocalDate joinedDate = TimeRules.displayDate(verifiedOfficeJoinedAt);
    boolean generalApplies =
        !joinedDate.isBefore(generalWindow.joinedFrom())
            && !joinedDate.isAfter(generalWindow.joinedThrough());
    return generalApplies && generalWindow.freeCalendarMonths() > special.freeMonths()
        ? Offer.GENERAL
        : special;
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
