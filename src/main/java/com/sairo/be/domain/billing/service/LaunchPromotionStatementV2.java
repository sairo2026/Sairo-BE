package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 출시 유료 프로모션 V2 문구의 조각, 조립 템플릿, 체크 문구 코드다. 조각은 내부 구현 확정 문구를 한 글자도 바꾸지 않고 옮긴 것이며 외부 법률 검토가 끝났다는 뜻이
 * 아니다. 서버는 템플릿의 {@code {..}} 자리표시를 치환해 최종 문구를 만들고 최종 문구의 해시를 기록한다. 템플릿 해시는 문서 대조용 값이라 저장하거나 응답에 싣지
 * 않는다.
 */
final class LaunchPromotionStatementV2 {

  static final String CONTRACT_V2_INSERT_1 =
      "정상 월 이용료의 첫 결제 예정일은 첫 결제가 승인된 시각을 기준으로 확정되며, 지금 승인한다고 가정하면 {정상가 첫 결제 예정일}입니다."
          + " 그 전에 따로 동의하지 않으면 청구하지 않고 {구독 종료 예정일}에 구독이 종료되며, 종료 후 30일 동안 자료를 조회하고 내려받을 수 있습니다.";

  static final String CONTRACT_V2_INSERT_2 =
      "정상 요금 전환에 동의한 뒤에는 매월 같은 날짜에 선불로 자동 결제되고, 갱신 7일 전에 금액과 결제일을 알려 드리며,"
          + " 요금이 오르면 새로 동의를 받습니다.";

  static final String FIRST_PAYMENT_FULL_REFUND_SENTENCE =
      "대표가 요청해 첫 결제 금액을 전액 환불받으면 이 구독 계약과 무료 기간 혜택이 함께 종료됩니다."
          + " 회사의 서비스 장애로 인한 환불, 일부 환불, 중복·잘못 청구를 바로잡는 환불은 구독을 종료하지 않습니다.";

  static final String FIRST_PURCHASE_CONSENT_V2 =
      "출시 유료 프로모션으로 {요금제명} 정액 요금제(업무 이용 정원 {정원}명)의 첫 결제 조건에 동의합니다."
          + " 첫 결제를 직접 승인하면 {카드사} 카드 끝 4자리 {끝 4자리}로 {첫 결제 금액}원(부가가치세 {첫 결제 VAT}원 포함,"
          + " 정상 월 이용료 {정상가}원에서 {할인율}% 할인)이 결제되고 그때부터 1개월간 유료 이용이 시작됩니다."
          + " 이어지는 {무료 개월}개월은 이용료를 청구하지 않으며 업무 이용은 그대로 유지됩니다."
          + " 무료 기간이 끝나면 정상 월 이용료 {정상가}원(부가가치세 {정상가 VAT}원 포함)이 적용됩니다."
          + " 정상 요금 자동결제는 예정일 전 30일 이내에 따로 동의해야 시작하며, 동의하지 않으면 청구하지 않고 구독이 종료됩니다."
          + " 정상 월 이용료의 첫 결제 예정일은 지금 승인한다고 가정하면 {정상가 첫 결제 예정일}이며"
          + " 실제 날짜는 첫 결제 승인 시각으로 확정됩니다."
          + " 정상 요금 전환에 동의한 뒤에는 매월 선불로 자동 결제되고 갱신 7일 전에 안내하며 요금이 오르면 새로 동의를 받습니다."
          + " "
          + FIRST_PAYMENT_FULL_REFUND_SENTENCE
          + " 이 동의만으로 결제가 실행되지는 않고 첫 결제가 성공하기 전에는 이용이 시작되지 않습니다."
          + " {해지·환불 고지} 구독 구매 약관 {약관 버전}에 동의합니다.";

  static final String RENEWAL_CONVERSION_CONSENT_V2_INSERT =
      "동의 기한은 {동의 기한}입니다. 동의하지 않거나 기한까지 응답하지 않으면 청구하지 않고 {구독 종료 예정일}에 구독이 종료되며,"
          + " 종료 후 30일 동안 자료를 조회하고 내려받을 수 있습니다."
          + " 첫 정상 요금 결제 전에는 구독 화면에서 동의를 철회하거나 구독을 해지할 수 있습니다."
          + " 동의한 뒤에는 매월 {결제 기준일}에 선불로 자동 결제되고 갱신 7일 전에 금액과 결제일을 알려 드리며,"
          + " 요금이 오르면 새로 동의를 받습니다.";

  static final String CHECK_FIRST_PAYMENT_V2_CODE = "CHECK_FIRST_PAYMENT_V2";
  static final String CHECK_FIRST_PAYMENT_V2 =
      "위 요금제, 첫 결제 금액, 무료 기간과 이후 정상 요금을 확인했고, 첫 결제를 승인하는 데 동의합니다."
          + " 정상 요금 자동결제는 별도로 동의한 뒤에만 시작됨을 확인했습니다.";

  static final String CHECK_REFUND_TERMS_V2_CODE = "CHECK_REFUND_TERMS_V2";
  static final String CHECK_REFUND_TERMS_V2 = "해지와 환불 조건(실제 결제한 금액 기준)을 확인했습니다.";

  static final String CHECK_CONVERSION_V2_CODE = "CHECK_CONVERSION_V2";
  static final String CHECK_CONVERSION_V2 =
      "전환일, 전환 전후 금액, 결제수단, 미동의·철회 시 처리를 확인하고 정상 요금 전환에 동의합니다.";

  private static final String CONTRACT_HEAD =
      "{요금제명} 정액 요금제(업무 이용 정원 {정원}명) 출시 유료 프로모션 계약을 확정합니다."
          + " 정상 월 이용료는 {정상가}원(부가가치세 {정상가 VAT}원 포함)입니다."
          + " 첫 1개월은 정상 월 이용료에서 {할인율}% 할인한 {첫 결제 금액}원(부가가치세 {첫 결제 VAT}원 포함)을 결제합니다.";

  private static final String CONTRACT_FREE_MONTHS =
      " 첫 유료 1개월이 끝난 뒤 이어지는 {무료 개월}개월은 이용료를 청구하지 않고 업무 이용을 그대로 유지하며, 무료 기간이 끝나면";

  private static final String CONTRACT_NO_FREE_MONTHS = " 첫 유료 1개월이 끝나면 이어서";

  private static final String CONTRACT_BODY =
      " 이 계약의 정상 월 이용료 {정상가}원으로 전환됩니다."
          + " 최초 정상 요금 전환은 예정일 전 30일 이내에 따로 동의해야 월 단위로 자동 갱신됩니다."
          + " 유료 기간과 무료 기간은 첫 결제가 승인된 시각부터 한국 시간 달력의 같은 날짜로"
          + " 계산하고, 그 날짜가 없는 달은 그달 말일로 맞춥니다. 가입비는 없습니다."
          + " 이 혜택은 중개사무소 등록 신원마다 한 번만 받을 수 있습니다."
          + " 구독 구매 약관 {약관 버전}에 동의합니다. 이 확정으로 결제가 실행되지 않습니다."
          + " 이용을 시작하려면 이 확정 뒤 자동 갱신 결제에 따로 동의하고"
          + " 첫 결제를 직접 승인해야 하며, 첫 결제가 성공하기 전에는 이용이 시작되지 않고 어떤 금액도 청구되지 않습니다. ";

  private static final String CONTRACT_V2_TAIL =
      CONTRACT_V2_INSERT_1
          + " "
          + CONTRACT_V2_INSERT_2
          + " "
          + FIRST_PAYMENT_FULL_REFUND_SENTENCE
          + " {해지·환불 고지}";

  static final String CONTRACT_V2_TEMPLATE =
      CONTRACT_HEAD + CONTRACT_FREE_MONTHS + CONTRACT_BODY + CONTRACT_V2_TAIL;

  static final String CONTRACT_V2_TEMPLATE_NO_FREE_MONTHS =
      CONTRACT_HEAD + CONTRACT_NO_FREE_MONTHS + CONTRACT_BODY + CONTRACT_V2_TAIL;

  static final String FIRST_PURCHASE_CONSENT_V2_TEMPLATE = FIRST_PURCHASE_CONSENT_V2;

  static final String RENEWAL_CONVERSION_CONSENT_V2_TEMPLATE =
      BillingQueryRepository.LAUNCH_RENEWAL_STATEMENT_PREFIX
          + " {요금제명} 정액 요금제(정원 {정원}명)의 최초 정상 결제 예정 시각은 {최초 정상 결제 예정 시각}입니다."
          + " 직전 이용료 {직전 이용료}원에서 정상 월 이용료 {정상가}원(부가가치세 {정상가 VAT}원 포함)으로 전환됩니다."
          + " 결제 수단은 등록한 카드({카드사}, 끝 4자리 {끝 4자리})입니다."
          + " 이 동의만으로 결제하지 않으며, 예정 시각부터 한 달 단위로 정상 요금으로 자동 갱신합니다."
          + " 전환하기 전에 구독을 해지하면 최초 정상 요금은 청구하지 않습니다."
          + " {해지·환불 고지} "
          + RENEWAL_CONVERSION_CONSENT_V2_INSERT
          + " 구독 구매 약관 {약관 버전}에 동의합니다.";

  static boolean supportsFirstPurchase(int freeMonths) {
    return freeMonths == 1 || freeMonths == 3;
  }

  private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]+)\\}");

  private LaunchPromotionStatementV2() {}

  static String firstPurchaseTemplate(boolean hasCardIssuer, boolean hasLastFour) {
    return FIRST_PURCHASE_CONSENT_V2_TEMPLATE.replace(
        "{카드사} 카드 끝 4자리 {끝 4자리}로",
        (hasCardIssuer ? "{카드사} 카드" : "등록된 카드") + (hasLastFour ? " 끝 4자리 {끝 4자리}로" : "로"));
  }

  static String renewalTemplate(boolean hasCardIssuer, boolean hasLastFour) {
    String card;
    if (hasLastFour) {
      card = hasCardIssuer ? "({카드사}, 끝 4자리 {끝 4자리})" : "(끝 4자리 {끝 4자리})";
    } else {
      card = hasCardIssuer ? "({카드사})" : "";
    }
    return RENEWAL_CONVERSION_CONSENT_V2_TEMPLATE.replace("({카드사}, 끝 4자리 {끝 4자리})", card);
  }

  static String render(String template, Map<String, String> values) {
    Matcher matcher = PLACEHOLDER.matcher(template);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String value = values.get(matcher.group(1));
      if (value == null) {
        throw new IllegalStateException("unresolved placeholder " + matcher.group(1));
      }
      matcher.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  static String templateBodySha256(String template) {
    String normalized =
        Normalizer.normalize(template, Normalizer.Form.NFC).replace("\r\n", "\n").strip();
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(normalized.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static List<LaunchPaidPromotionService.CheckItem> firstPaymentChecks() {
    return List.of(
        new LaunchPaidPromotionService.CheckItem(
            CHECK_FIRST_PAYMENT_V2_CODE, CHECK_FIRST_PAYMENT_V2),
        new LaunchPaidPromotionService.CheckItem(
            CHECK_REFUND_TERMS_V2_CODE, CHECK_REFUND_TERMS_V2));
  }

  static List<LaunchPaidPromotionService.CheckItem> conversionChecks() {
    return List.of(
        new LaunchPaidPromotionService.CheckItem(CHECK_CONVERSION_V2_CODE, CHECK_CONVERSION_V2),
        new LaunchPaidPromotionService.CheckItem(
            CHECK_REFUND_TERMS_V2_CODE, CHECK_REFUND_TERMS_V2));
  }
}
