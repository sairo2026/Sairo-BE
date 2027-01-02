package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.FailureCategory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class FailureCategories {

  private static final List<String> UNUSABLE_MARKERS =
      List.of(
          "INVALID_CARD",
          "STOPPED_CARD",
          "EXPIRED_CARD",
          "NOT_SUPPORTED_CARD",
          "INVALID_STOPPED",
          "LOST_STOLEN",
          "REMOVED_BILLING_KEY",
          "NOT_FOUND_BILLING_KEY",
          "STUB_UNUSABLE");
  private static final List<String> FUNDS_MARKERS =
      List.of("BALANCE", "LIMIT", "INSUFFICIENT", "EXCEED");

  /**
   * 표지어로 가릴 수 없는 토스 오류 코드다. 토스 오류 코드 문서에서 REJECT_CARD_PAYMENT는 "한도초과 혹은 잔액부족으로 결제에 실패했습니다.",
   * REJECT_ACCOUNT_PAYMENT는 "잔액부족으로 결제에 실패했습니다."다.
   */
  private static final List<String> FUNDS_CODES =
      List.of("REJECT_CARD_PAYMENT", "REJECT_ACCOUNT_PAYMENT");

  public static final String RELEASED_BY_OPERATOR = "RELEASED_BY_OPERATOR";

  public static final String NOT_SENT = "NOT_SENT_BY_FINAL_CHECK";

  public static final String CLOSED_BY_INQUIRY = "CLOSED_BY_ORDER_INQUIRY";

  private static final Set<String> RECHECKED_AFTER_CLOSING =
      Set.of(RELEASED_BY_OPERATOR, CLOSED_BY_INQUIRY);

  private static final Set<String> INTERNAL_CLOSING_CODES =
      Set.of(RELEASED_BY_OPERATOR, NOT_SENT, CLOSED_BY_INQUIRY);

  private static final Set<String> CONFIRMED_DECLINE_CODES =
      Set.of(
          "INVALID_STOPPED_CARD",
          "INVALID_REJECT_CARD",
          "INVALID_CARD",
          "INVALID_CARD_EXPIRATION",
          "INVALID_CARD_NUMBER",
          "INVALID_CARD_COMPANY",
          "INVALID_CARD_PASSWORD",
          "INVALID_CARD_IDENTITY",
          "INVALID_CARD_LOST_OR_STOLEN",
          "INVALID_PASSWORD",
          "NOT_SUPPORTED_CARD_TYPE",
          "NOT_REGISTERED_CARD_COMPANY",
          "NOT_SUPPORTED_METHOD",
          "NOT_SUPPORTED_INSTALLMENT_PLAN_CARD_OR_MERCHANT",
          "NOT_SUPPORTED_MONTHLY_INSTALLMENT_PLAN",
          "INVALID_CARD_INSTALLMENT_PLAN",
          "EXCEED_MAX_CARD_INSTALLMENT_PLAN",
          "INVALID_BILL_KEY_REQUEST",
          "NOT_FOUND_BILLING",
          "NOT_MATCHES_CUSTOMER_KEY",
          "BELOW_MINIMUM_AMOUNT",
          "NOT_ALLOWED_POINT_USE",
          "RESTRICTED_TRANSFER_ACCOUNT",
          "INVALID_ACCOUNT_INFO_RE_REGISTER",
          "REJECT_TOSSPAY_INVALID_ACCOUNT",
          "NOT_AVAILABLE_PAYMENT",
          "NOT_AVAILABLE_BANK",
          "MAINTAINED_METHOD",
          "REJECT_CARD_PAYMENT",
          "REJECT_ACCOUNT_PAYMENT",
          "REJECT_CARD_COMPANY",
          "EXCEED_MAX_AUTH_COUNT",
          "EXCEED_MAX_AMOUNT",
          "EXCEED_MAX_PAYMENT_AMOUNT",
          "EXCEED_MAX_DAILY_PAYMENT_COUNT",
          "EXCEED_MAX_ONE_DAY_AMOUNT",
          "EXCEED_MAX_MONTHLY_PAYMENT_AMOUNT",
          "EXCEED_MAX_ONE_DAY_WITHDRAW_AMOUNT",
          "EXCEED_MAX_ONE_TIME_WITHDRAW_AMOUNT",
          "KYC_BLOCKED",
          "STUB_DECLINED");

  private static final Set<String> CLOSED_UNPAID_CODES =
      Stream.concat(CONFIRMED_DECLINE_CODES.stream(), INTERNAL_CLOSING_CODES.stream())
          .collect(Collectors.toUnmodifiableSet());

  private static final List<Duration> RETRY_OFFSETS =
      List.of(Duration.ofHours(1), Duration.ofDays(3), Duration.ofDays(7));

  /** 출처를 확인할 수 없는 카드라 청구하지 않고 재등록을 안내할 때 결제 실패 안내에 넣는 사유 문구다. */
  public static final String PAYMENT_METHOD_REREGISTRATION_LABEL = "카드 재등록 필요";

  private FailureCategories() {}

  public static boolean isConfirmedDecline(String failureCode) {
    return failureCode != null && CONFIRMED_DECLINE_CODES.contains(failureCode);
  }

  public static Set<String> recheckedAfterClosing() {
    return RECHECKED_AFTER_CLOSING;
  }

  public static Set<String> closedUnpaidCodes() {
    return CLOSED_UNPAID_CODES;
  }

  public static FailureCategory from(String failureCode) {
    if (failureCode == null || failureCode.isBlank()) {
      return FailureCategory.OTHER;
    }
    String code = failureCode.toUpperCase(Locale.ROOT);
    if (code.contains("TIMEOUT")) {
      return FailureCategory.TIMEOUT;
    }
    if (UNUSABLE_MARKERS.stream().anyMatch(code::contains)) {
      return FailureCategory.CARD_UNUSABLE;
    }
    if (FUNDS_CODES.contains(code) || FUNDS_MARKERS.stream().anyMatch(code::contains)) {
      return FailureCategory.INSUFFICIENT_FUNDS;
    }
    return FailureCategory.OTHER;
  }

  /** 결제 실패 안내에 넣는 사유 문구다. */
  public static String label(FailureCategory category) {
    if (category == null) {
      return "결제사 처리 실패";
    }
    return switch (category) {
      case CARD_UNUSABLE -> "카드 사용 불가";
      case INSUFFICIENT_FUNDS -> "잔액 또는 한도 부족";
      case TIMEOUT -> "결제사 응답 지연";
      case OTHER -> "결제사 처리 실패";
    };
  }

  public static Instant nextRetryAt(Instant dueAt, int failedAttemptNo, FailureCategory category) {
    if (category == FailureCategory.CARD_UNUSABLE
        || failedAttemptNo < 1
        || failedAttemptNo > RETRY_OFFSETS.size()) {
      return null;
    }
    return dueAt.plus(RETRY_OFFSETS.get(failedAttemptNo - 1));
  }
}
