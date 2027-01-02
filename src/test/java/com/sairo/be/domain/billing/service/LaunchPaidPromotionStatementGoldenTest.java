package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.StoredContract;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LaunchPaidPromotionStatementGoldenTest {

  private static final String NOTICE = LaunchPaidPromotionService.CANCELLATION_REFUND_NOTICE;

  private static StoredContract contract(int freeMonths) {
    Instant firstPayment = Instant.parse("2026-12-20T01:00:00Z");
    return contract(freeMonths, firstPayment, BillingPeriods.boundary(firstPayment, 4));
  }

  private static StoredContract contract(int freeMonths, Instant firstPayment, Instant freeEnd) {
    return new StoredContract(
        UUID.fromString("00000000-0000-0000-0000-000000000001"),
        1L,
        1L,
        "PERSONAL",
        "개인",
        1,
        1,
        39_000L,
        3_545L,
        50,
        19_500L,
        1_773L,
        freeMonths,
        "1.1",
        "LAUNCH_PAID_PROMOTION_CONTRACT_V1",
        "x",
        "x",
        Instant.parse("2026-12-19T01:00:00Z"),
        firstPayment,
        BillingPeriods.boundary(firstPayment, 1),
        freeEnd,
        null,
        null,
        null);
  }

  private static String contractV1(int freeMonths) {
    return LaunchPaidPromotionService.contractStatement(
        "개인", 1, 39_000, 3_545, 50, 19_500, 1_773, freeMonths, "1.1");
  }

  private static String contractV2(int freeMonths, Instant firstNormalChargeAt) {
    return LaunchPaidPromotionService.contractStatementV2(
        "개인", 1, 39_000, 3_545, 50, 19_500, 1_773, freeMonths, "1.1", firstNormalChargeAt);
  }

  private static String hash(String statement) {
    return FlatRateContractService.sha256(statement);
  }

  @Test
  void V1_문구_해시는_변하지_않는다() {
    assertThat(hash(contractV1(3)))
        .isEqualTo("8f2f9711f37bc5dfb57c34102be8011abe4d55aa0172b131e0f642f1d9268c70");
    assertThat(hash(contractV1(0)))
        .isEqualTo("1999958b26d4b4400fb2a8ca052ca0d5dfd2e0b88b33aac6fb86947df25e90d7");
    assertThat(hash(LaunchPaidPromotionService.consentStatement(contract(3), "1.1", false)))
        .isEqualTo("4252f5f1d0707d49ed0242d38943544737b964a3b91fef2ac7c68879dcb86a58");
    assertThat(hash(LaunchPaidPromotionService.consentStatement(contract(3), "1.1", true)))
        .isEqualTo("1d3c6a8c79385b8d7d17a1e2e3b70082690c03ce2620642eaacac7375d37791e");
    assertThat(
            hash(
                LaunchPaidPromotionService.renewalConsentStatement(
                    contract(3), "1.1", "국민카드", "1234")))
        .isEqualTo("a03cef4c83ab0208ff9674872aa868f1f4932630974ba126cac222134a749ab0");
    assertThat(
            hash(
                LaunchPaidPromotionService.renewalConsentStatement(
                    contract(0), "1.1", "국민카드", "1234")))
        .isEqualTo("4e63d639293d2bb55dd875ab15286437f821aba2773da16ba17dff0adb7819a1");
  }

  @Test
  void V2_계약_문구는_V1_문구의_해지환불_고지_앞에_두_문장만_더한다() {
    String v1 = contractV1(3);
    String v2 = contractV2(3, Instant.parse("2027-04-19T15:00:00Z"));

    String v1Head = v1.substring(0, v1.length() - NOTICE.length());
    assertThat(v2).startsWith(v1Head).endsWith(NOTICE);
    assertThat(hash(v2)).isNotEqualTo(hash(v1));
    assertThat(v2)
        .contains("지금 승인한다고 가정하면 2027년 4월 20일입니다")
        .contains("2027년 4월 20일에 구독이 종료되며")
        .contains("요금이 오르면 새로 동의를 받습니다");
  }

  @Test
  void V2_계약_문구는_정상가_첫_결제_예정일이_바뀌면_해시가_바뀐다() {
    String first = contractV2(3, Instant.parse("2027-04-19T15:00:00Z"));
    String sameDay = contractV2(3, Instant.parse("2027-04-20T14:59:00Z"));
    String nextDay = contractV2(3, Instant.parse("2027-04-20T15:00:00Z"));

    assertThat(hash(first)).isEqualTo(hash(sameDay));
    assertThat(hash(first)).isNotEqualTo(hash(nextDay));
  }

  @Test
  void V2_정상가_전환_문구는_같은_접두어로_시작하고_V1_본문_뒤에_기한과_미동의_처리를_더한다() {
    String v1 =
        LaunchPaidPromotionService.renewalConsentStatement(contract(3), "1.1", "국민카드", "1234");
    String v2 =
        LaunchPaidPromotionService.renewalConsentStatementV2(contract(3), "1.1", "국민카드", "1234");

    assertThat(v2).startsWith(BillingQueryRepository.LAUNCH_RENEWAL_STATEMENT_PREFIX);
    String v1Head = v1.substring(0, v1.indexOf(NOTICE) + NOTICE.length());
    assertThat(v2).startsWith(v1Head);
    assertThat(v2).endsWith(" 구독 구매 약관 1.1에 동의합니다.");
    assertThat(hash(v2)).isNotEqualTo(hash(v1));
    assertThat(v2)
        .contains("동의 기한은 2027년 4월 20일 10:00입니다")
        .contains("청구하지 않고 2027년 4월 20일에 구독이 종료되며")
        .contains("매월 20일(그 날짜가 없는 달은 그달 말일)에 선불로 자동 결제되고");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 3})
  void V2_정상가_전환_문구의_결제일은_12월_어느_날에_첫_결제해도_실제_갱신일과_같다(int freeMonths) {
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    for (int day = 1; day <= 31; day++) {
      Instant firstPayment = LocalDate.of(2026, 12, day).atTime(10, 0).atZone(seoul).toInstant();
      Instant freeEnd = BillingPeriods.boundary(firstPayment, 1 + freeMonths);

      assertThat(
              LaunchPaidPromotionService.renewalConsentStatementV2(
                  contract(freeMonths, firstPayment, freeEnd), "1.1", "국민카드", "1234"))
          .contains("매월 " + day + "일(그 날짜가 없는 달은 그달 말일)에 선불로 자동 결제되고");

      Instant charge = freeEnd;
      for (int month = 0; month < 13; month++) {
        LocalDate date = charge.atZone(seoul).toLocalDate();
        assertThat(date.getDayOfMonth()).isEqualTo(Math.min(day, date.lengthOfMonth()));
        charge = BillingJobService.nextBoundary(firstPayment, charge);
      }
    }
  }
}
