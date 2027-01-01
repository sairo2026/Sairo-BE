package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.entity.FailureCategory;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FailureCategoriesTest {

  @ParameterizedTest
  @CsvSource({
    "EXPIRED_CARD, CARD_UNUSABLE",
    "INVALID_STOPPED_CARD, CARD_UNUSABLE",
    "NOT_SUPPORTED_CARD_TYPE, CARD_UNUSABLE",
    "EXCEED_MAX_AMOUNT, INSUFFICIENT_FUNDS",
    "NOT_ENOUGH_BALANCE, INSUFFICIENT_FUNDS",
    "REJECT_CARD_PAYMENT, INSUFFICIENT_FUNDS",
    "REJECT_ACCOUNT_PAYMENT, INSUFFICIENT_FUNDS",
    "EXCEED_MAX_ONE_DAY_AMOUNT, INSUFFICIENT_FUNDS",
    "INVALID_CARD_LOST_OR_STOLEN, CARD_UNUSABLE",
    "INVALID_CARD_EXPIRATION, CARD_UNUSABLE",
    "INVALID_CARD_NUMBER, CARD_UNUSABLE",
    "INVALID_CARD_INFO_RE_REGISTER, CARD_UNUSABLE",
    "ALREADY_REMOVED_BILLING_KEY, CARD_UNUSABLE",
    "NOT_FOUND_BILLING_KEY, CARD_UNUSABLE",
    "REJECT_CARD_COMPANY, OTHER",
    "PROVIDER_TIMEOUT, TIMEOUT",
    "STUB_DECLINED, OTHER",
    "UNKNOWN_ERROR, OTHER"
  })
  void 결제대행사_오류_코드를_실패_분류로_바꾼다(String code, FailureCategory expected) {
    assertThat(FailureCategories.from(code)).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "INVALID_STOPPED_CARD",
        "INVALID_REJECT_CARD",
        "INVALID_CARD_EXPIRATION",
        "INVALID_CARD_NUMBER",
        "INVALID_BILL_KEY_REQUEST",
        "NOT_SUPPORTED_CARD_TYPE",
        "NOT_SUPPORTED_INSTALLMENT_PLAN_CARD_OR_MERCHANT",
        "INVALID_CARD_INSTALLMENT_PLAN",
        "NOT_MATCHES_CUSTOMER_KEY",
        "BELOW_MINIMUM_AMOUNT",
        "NOT_REGISTERED_CARD_COMPANY",
        "NOT_SUPPORTED_MONTHLY_INSTALLMENT_PLAN",
        "INVALID_CARD_LOST_OR_STOLEN",
        "REJECT_CARD_PAYMENT",
        "REJECT_ACCOUNT_PAYMENT",
        "REJECT_CARD_COMPANY",
        "EXCEED_MAX_AUTH_COUNT",
        "KYC_BLOCKED",
        "NOT_FOUND_BILLING"
      })
  void 자동결제_승인_문서의_카드_거절은_모두_확정_거절이다(String code) {
    assertThat(FailureCategories.isConfirmedDecline(code)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "DUPLICATED_ORDER_ID",
        "INVALID_REQUEST",
        "PROVIDER_ERROR",
        "CARD_PROCESSING_ERROR",
        "ALREADY_PROCESSED_PAYMENT",
        "FAILED_CARD_COMPANY_RESPONSE",
        "NOT_FOUND",
        "CANCELED",
        "UNKNOWN"
      })
  void 승인_여부를_알_수_없는_사유는_확정_거절이_아니다(String code) {
    assertThat(FailureCategories.isConfirmedDecline(code)).isFalse();
  }

  @Test
  void 한도초과_잔액부족_거절은_안내_사유도_잔액_한도_부족이다() {
    assertThat(FailureCategories.label(FailureCategories.from("REJECT_CARD_PAYMENT")))
        .isEqualTo("잔액 또는 한도 부족");
  }

  @Test
  void 오류_코드가_없으면_기타로_분류한다() {
    assertThat(FailureCategories.from(null)).isEqualTo(FailureCategory.OTHER);
    assertThat(FailureCategories.from(" ")).isEqualTo(FailureCategory.OTHER);
  }

  @Test
  void 자동_재시도는_D0_1시간_3일_7일이고_네_번째_실패_뒤에는_없다() {
    Instant d0 = Instant.parse("2027-01-01T00:00:00Z");
    assertThat(FailureCategories.nextRetryAt(d0, 1, FailureCategory.OTHER))
        .isEqualTo(d0.plus(Duration.ofHours(1)));
    assertThat(FailureCategories.nextRetryAt(d0, 2, FailureCategory.INSUFFICIENT_FUNDS))
        .isEqualTo(d0.plus(Duration.ofDays(3)));
    assertThat(FailureCategories.nextRetryAt(d0, 3, FailureCategory.TIMEOUT))
        .isEqualTo(d0.plus(Duration.ofDays(7)));
    assertThat(FailureCategories.nextRetryAt(d0, 4, FailureCategory.OTHER)).isNull();
    assertThat(FailureCategories.nextRetryAt(d0, 0, FailureCategory.OTHER)).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "INVALID_STOPPED_CARD, true",
    "INVALID_REJECT_CARD, true",
    "INVALID_CARD, true",
    "INVALID_CARD_EXPIRATION, true",
    "INVALID_CARD_NUMBER, true",
    "INVALID_CARD_PASSWORD, true",
    "INVALID_CARD_IDENTITY, true",
    "INVALID_CARD_LOST_OR_STOLEN, true",
    "INVALID_PASSWORD, true",
    "NOT_SUPPORTED_CARD_TYPE, true",
    "NOT_REGISTERED_CARD_COMPANY, true",
    "REJECT_CARD_PAYMENT, true",
    "REJECT_ACCOUNT_PAYMENT, true",
    "REJECT_CARD_COMPANY, true",
    "EXCEED_MAX_AUTH_COUNT, true",
    "EXCEED_MAX_AMOUNT, true",
    "EXCEED_MAX_PAYMENT_AMOUNT, true",
    "EXCEED_MAX_DAILY_PAYMENT_COUNT, true",
    "EXCEED_MAX_ONE_DAY_AMOUNT, true",
    "EXCEED_MAX_MONTHLY_PAYMENT_AMOUNT, true",
    "EXCEED_MAX_ONE_DAY_WITHDRAW_AMOUNT, true",
    "EXCEED_MAX_ONE_TIME_WITHDRAW_AMOUNT, true",
    "KYC_BLOCKED, true",
    "FDS_ERROR, false",
    "ABORTED, false",
    "CHARGE_NOT_FOUND, false",
    "EXCEED_UNKNOWN_CASE, false",
    "RELEASED_BY_OPERATOR, false",
    "NOT_SENT_BY_FINAL_CHECK, false",
    "CLOSED_BY_ORDER_INQUIRY, false",
    "NOT_FOUND, false",
    "UNKNOWN, false",
    "INVALID_REQUEST, false",
    "REQUEST_TIMEOUT, false",
    "CANCELED, false",
    "EXPIRED, false",
    "DUPLICATED_ORDER_ID, false",
    "ALREADY_PROCESSED_PAYMENT, false",
    "ALREADY_PROCESSING_REQUEST, false",
    "PROVIDER_ERROR, false",
    "CARD_PROCESSING_ERROR, false",
    "FAILED_CARD_COMPANY_RESPONSE, false",
    "FORBIDDEN_CONSECUTIVE_REQUEST, false",
    "INVALID_BILL_KEY_REQUEST, true",
    "NOT_MATCHES_CUSTOMER_KEY, true",
    "NOT_FOUND_BILLING_KEY, false",
    "EXCEED_MAX_QUERY_LIMIT, false",
    "EXCEED_MAX_REFUND_AMOUNT, false",
    ", false"
  })
  void 카드사가_분명히_거절한_코드만_확정_거절로_본다(String code, boolean expected) {
    assertThat(FailureCategories.isConfirmedDecline(code)).isEqualTo(expected);
  }

  @Test
  void 내부_종료_코드는_미결제로_닫힌_것이지만_결제사의_확정_거절은_아니다() {
    assertThat(FailureCategories.closedUnpaidCodes())
        .contains(
            FailureCategories.NOT_SENT,
            FailureCategories.RELEASED_BY_OPERATOR,
            FailureCategories.CLOSED_BY_INQUIRY,
            "REJECT_CARD_COMPANY")
        .doesNotContain("NOT_FOUND", "CANCELED", "UNKNOWN");
  }

  @Test
  void 명확한_사용불가_카드는_자동_재시도를_멈춘다() {
    assertThat(
            FailureCategories.nextRetryAt(
                Instant.parse("2027-01-01T00:00:00Z"), 1, FailureCategory.CARD_UNUSABLE))
        .isNull();
  }

  @Test
  void 다음_회차_경계는_기준일_원래_일자를_기준으로_계산한다() {
    Instant anchor = Instant.parse("2027-01-31T09:00:00+09:00");
    assertThat(BillingJobService.nextBoundary(anchor, anchor))
        .isEqualTo(Instant.parse("2027-02-28T09:00:00+09:00"));
    assertThat(BillingJobService.nextBoundary(anchor, Instant.parse("2027-02-28T09:00:00+09:00")))
        .isEqualTo(Instant.parse("2027-03-31T09:00:00+09:00"));
    assertThat(BillingJobService.nextBoundary(null, anchor))
        .isEqualTo(Instant.parse("2027-02-28T09:00:00+09:00"));
  }
}
