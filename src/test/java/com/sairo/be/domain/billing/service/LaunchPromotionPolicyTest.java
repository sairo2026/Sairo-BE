package com.sairo.be.domain.billing.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Decision;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.GeneralWindow;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Offer;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LaunchPromotionPolicyTest {
  private static final GeneralWindow WINDOW =
      new GeneralWindow(LocalDate.of(2026, 12, 7), LocalDate.of(2027, 3, 31), "Asia/Seoul", 3);

  @ParameterizedTest
  @CsvSource({
    "2026-12-06T14:59:59.999999999Z, NONE",
    "2026-12-06T15:00:00Z, GENERAL",
    "2027-03-31T14:59:59.999999999Z, GENERAL",
    "2027-03-31T15:00:00Z, NONE"
  })
  void generalWindowIncludesBothKoreanCalendarBoundaryDates(String joinTime, Offer expected) {
    Instant joinedAt = Instant.parse(joinTime);
    Decision decision =
        LaunchPromotionPolicy.evaluate(WINDOW, joinedAt, false, false, joinedAt, null);

    assertEquals(expected, decision.offer());
    assertFalse(decision.awaitingAvailability());
    assertEquals(expected == Offer.GENERAL ? joinedAt : null, decision.startsAt());
  }

  @ParameterizedTest
  @CsvSource({
    "2026-12-07T00:00:00+09:00, 2027-03-07T00:00:00+09:00",
    "2026-12-31T09:30:15.123456789+09:00, 2027-03-31T09:30:15.123456789+09:00",
    "2027-01-31T09:30:15.123456789+09:00, 2027-04-30T09:30:15.123456789+09:00",
    "2027-02-28T23:59:59+09:00, 2027-05-28T23:59:59+09:00",
    "2027-03-31T23:59:59.999999999+09:00, 2027-06-30T23:59:59.999999999+09:00"
  })
  void generalBenefitKeepsTheJoinedTimeAndFallsBackToEndOfMonth(String joined, String ends) {
    Instant joinedAt = Instant.parse(joined);
    Instant availability = Instant.parse("2026-12-07T00:00:00+09:00");
    Decision decision =
        LaunchPromotionPolicy.evaluate(WINDOW, joinedAt, false, false, availability, null);

    assertEquals(Offer.GENERAL, decision.offer());
    assertEquals(3, decision.offer().freeMonths());
    assertEquals(joinedAt, decision.startsAt());
    assertEquals(Instant.parse(ends), decision.endsAt());
  }

  @ParameterizedTest
  @CsvSource({
    "2026-11-30T23:59:59+09:00, false, true, OUTREACH, 2027-02-28T23:59:59+09:00",
    "2027-11-30T23:59:59+09:00, false, true, OUTREACH, 2028-02-29T23:59:59+09:00",
    "2028-02-29T09:00:00+09:00, true, false, INTERVIEW, 2028-08-29T09:00:00+09:00",
    "2027-01-31T09:00:00+09:00, true, true, INTERVIEW, 2027-07-31T09:00:00+09:00",
    "2027-04-01T00:00:00+09:00, true, true, INTERVIEW, 2027-10-01T00:00:00+09:00"
  })
  void specialOffersRequireVerificationAndUseTheSingleBestBenefit(
      String joined, boolean interview, boolean outreach, Offer expectedOffer, String ends) {
    Instant joinedAt = Instant.parse(joined);
    Decision decision =
        LaunchPromotionPolicy.evaluate(WINDOW, joinedAt, interview, outreach, joinedAt, null);

    assertEquals(expectedOffer, decision.offer());
    assertEquals(joinedAt, decision.startsAt());
    assertEquals(Instant.parse(ends), decision.endsAt());
  }

  @Test
  void eligibleOfficeWaitsAndKeepsThreeMonthsAfterDelayedAvailability() {
    Instant joinedAt = Instant.parse("2027-03-31T10:00:00+09:00");
    Instant availableAt = Instant.parse("2027-05-31T17:24:10.123456789+09:00");
    Instant legacyEnd = Instant.parse("2027-07-31T10:00:00+09:00");

    Decision pending =
        LaunchPromotionPolicy.evaluate(WINDOW, joinedAt, false, false, null, legacyEnd);
    assertEquals(Offer.GENERAL, pending.offer());
    assertTrue(pending.awaitingAvailability());
    assertNull(pending.startsAt());
    assertNull(pending.endsAt());

    Decision available =
        LaunchPromotionPolicy.evaluate(WINDOW, joinedAt, false, false, availableAt, legacyEnd);
    assertFalse(available.awaitingAvailability());
    assertEquals(availableAt, available.startsAt());
    assertEquals(Instant.parse("2027-08-31T17:24:10.123456789+09:00"), available.endsAt());
  }

  @ParameterizedTest
  @CsvSource({
    "2027-07-31T08:59:59.999999999+09:00, 2027-07-31T09:00:00+09:00",
    "2027-07-31T09:00:00+09:00, 2027-07-31T09:00:00+09:00",
    "2027-07-31T09:00:00.000000001+09:00, 2027-07-31T09:00:00.000000001+09:00",
    "2027-12-31T09:00:00+09:00, 2027-12-31T09:00:00+09:00"
  })
  void strongerOfferSupersedesLegacyOnlyWhenItsEndIsLater(String legacy, String ends) {
    Instant joinedAt = Instant.parse("2027-01-31T09:00:00+09:00");
    Decision decision =
        LaunchPromotionPolicy.evaluate(
            WINDOW, joinedAt, true, true, joinedAt, Instant.parse(legacy));

    assertEquals(Offer.INTERVIEW, decision.offer());
    assertEquals(6, decision.offer().freeMonths());
    assertEquals(joinedAt, decision.startsAt());
    assertEquals(Instant.parse(ends), decision.endsAt());
  }

  @Test
  void verifiedLegacyIsPreservedWithoutAnEligibleLaunchOffer() {
    Instant joinedAt = Instant.parse("2027-04-01T00:00:00+09:00");
    Instant legacyEnd = Instant.parse("2027-07-31T09:00:00+09:00");

    Decision ineligible =
        LaunchPromotionPolicy.evaluate(WINDOW, joinedAt, false, false, joinedAt, legacyEnd);
    assertEquals(new Decision(Offer.NONE, null, legacyEnd), ineligible);

    Decision unverifiedJoin =
        LaunchPromotionPolicy.evaluate(WINDOW, null, true, true, joinedAt, legacyEnd);
    assertEquals(new Decision(Offer.NONE, null, legacyEnd), unverifiedJoin);
    assertFalse(unverifiedJoin.awaitingAvailability());
  }

  @Test
  void approvedWindowControlsGeneralDuration() {
    var extended =
        new GeneralWindow(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 4, 30), "Asia/Seoul", 4);
    Instant joined = Instant.parse("2027-04-15T10:00:00+09:00");
    Decision decision = LaunchPromotionPolicy.evaluate(extended, joined, false, true, joined, null);

    assertEquals(Offer.GENERAL, decision.offer());
    assertEquals(Instant.parse("2027-08-15T10:00:00+09:00"), decision.endsAt());
  }

  @Test
  void aLongerApprovedGeneralBenefitWinsWithoutAddingSpecialMonths() {
    var general =
        new GeneralWindow(LocalDate.of(2027, 4, 1), LocalDate.of(2027, 4, 30), "Asia/Seoul", 7);
    Instant joined = Instant.parse("2027-04-15T10:00:00+09:00");

    var decision = LaunchPromotionPolicy.evaluate(general, joined, true, true, joined, null);

    assertEquals(Offer.GENERAL, decision.offer());
    assertEquals(Instant.parse("2027-11-15T10:00:00+09:00"), decision.endsAt());
  }

  @Test
  void pausedGeneralPolicyDoesNotRemoveAnApprovedSpecialTarget() {
    Instant joined = Instant.parse("2027-02-15T10:00:00+09:00");

    assertEquals(
        Offer.NONE, LaunchPromotionPolicy.evaluate(null, joined, false, false, null, null).offer());
    assertEquals(
        Offer.INTERVIEW,
        LaunchPromotionPolicy.evaluate(null, joined, true, false, null, null).offer());
  }
}
