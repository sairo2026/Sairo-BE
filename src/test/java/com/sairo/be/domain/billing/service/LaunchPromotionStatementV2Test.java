package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.StoredContract;
import java.text.Normalizer;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LaunchPromotionStatementV2Test {

  private static final String NOTICE = LaunchPaidPromotionService.CANCELLATION_REFUND_NOTICE;
  private static final Instant FIRST_NORMAL = Instant.parse("2027-04-19T15:00:00Z");

  private static StoredContract contract(int freeMonths) {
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
        "LAUNCH_PAID_PROMOTION_CONTRACT_V2",
        "x",
        "x",
        Instant.parse("2026-12-19T01:00:00Z"),
        Instant.parse("2026-12-20T01:00:00Z"),
        Instant.parse("2027-01-20T01:00:00Z"),
        Instant.parse("2027-04-20T01:00:00Z"),
        null,
        null,
        null);
  }

  private static String contractV1(int freeMonths) {
    return LaunchPaidPromotionService.contractStatement(
        "개인", 1, 39_000, 3_545, 50, 19_500, 1_773, freeMonths, "1.1");
  }

  private static String contractV2(int freeMonths) {
    return LaunchPaidPromotionService.contractStatementV2(
        "개인", 1, 39_000, 3_545, 50, 19_500, 1_773, freeMonths, "1.1", FIRST_NORMAL);
  }

  private static String consentV2(int freeMonths) {
    return LaunchPaidPromotionService.consentStatementV2(
        contract(freeMonths), "1.1", "국민카드", "1234", FIRST_NORMAL);
  }

  private static String renewalV2() {
    return LaunchPaidPromotionService.renewalConsentStatementV2(contract(3), "1.1", "국민카드", "1234");
  }

  private static int occurrences(String text, String part) {
    int count = 0;
    for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
      count++;
    }
    return count;
  }

  @Test
  void 확정_조각의_해시는_문서_표와_같다() {
    Map<String, String> expected =
        Map.of(
            LaunchPromotionStatementV2.CONTRACT_V2_INSERT_1,
            "5ef73c5ad9b89c15ac96121b83b29f3bb9b8def9c6796f2265b1bd2f1490ebd2",
            LaunchPromotionStatementV2.CONTRACT_V2_INSERT_2,
            "a8a61c1cb588426141ded1868bb2db626b6bfa9ad0059da06472c042cdada980",
            LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE,
            "c78f2696894d3cd430a102fc0b0c6fe8564082d6b3a48b0334a679a752dc7645",
            LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2,
            "32113cd169069f6a986971580b5d17cf09fbf3e93f3ca48d98b1175ae02d2148",
            LaunchPromotionStatementV2.CHECK_FIRST_PAYMENT_V2,
            "954efcf5171e13c46ebd1133155ac8d680ac9f99844205d99ee7c91d1a787124",
            LaunchPromotionStatementV2.CHECK_REFUND_TERMS_V2,
            "be933279280a99c85a5b696a11954a9d773031cb2d12fd400f45387613235535",
            LaunchPromotionStatementV2.RENEWAL_CONVERSION_CONSENT_V2_INSERT,
            "36fda8e8fe0fc5c1e53cd936425bc58838774853939d7e40d714160839f003c2",
            LaunchPromotionStatementV2.CHECK_CONVERSION_V2,
            "df945042fac26bb62b9d6025483fe0f8e3d7781da7030ec8626f27a1fdaf349a");

    expected.forEach(
        (fragment, hash) ->
            assertThat(LaunchPromotionStatementV2.templateBodySha256(fragment)).isEqualTo(hash));
  }

  @Test
  void 조각은_정규화된_형태이고_체크_코드는_확정_문자열이다() {
    for (String fragment :
        java.util.List.of(
            LaunchPromotionStatementV2.CONTRACT_V2_INSERT_1,
            LaunchPromotionStatementV2.CONTRACT_V2_INSERT_2,
            LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE,
            LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2,
            LaunchPromotionStatementV2.RENEWAL_CONVERSION_CONSENT_V2_INSERT,
            LaunchPromotionStatementV2.CHECK_FIRST_PAYMENT_V2,
            LaunchPromotionStatementV2.CHECK_REFUND_TERMS_V2,
            LaunchPromotionStatementV2.CHECK_CONVERSION_V2)) {
      assertThat(Normalizer.isNormalized(fragment, Normalizer.Form.NFC)).isTrue();
      assertThat(fragment).doesNotContain("\r").isEqualTo(fragment.strip());
    }
    assertThat(LaunchPromotionStatementV2.CHECK_FIRST_PAYMENT_V2_CODE)
        .isEqualTo("CHECK_FIRST_PAYMENT_V2");
    assertThat(LaunchPromotionStatementV2.CHECK_REFUND_TERMS_V2_CODE)
        .isEqualTo("CHECK_REFUND_TERMS_V2");
    assertThat(LaunchPromotionStatementV2.CHECK_CONVERSION_V2_CODE)
        .isEqualTo("CHECK_CONVERSION_V2");
  }

  @Test
  void 조립한_계약_템플릿에는_세_조각이_각각_정확히_한_번_순서대로_들어간다() {
    for (String template :
        java.util.List.of(
            LaunchPromotionStatementV2.CONTRACT_V2_TEMPLATE,
            LaunchPromotionStatementV2.CONTRACT_V2_TEMPLATE_NO_FREE_MONTHS)) {
      assertThat(occurrences(template, LaunchPromotionStatementV2.CONTRACT_V2_INSERT_1))
          .isEqualTo(1);
      assertThat(occurrences(template, LaunchPromotionStatementV2.CONTRACT_V2_INSERT_2))
          .isEqualTo(1);
      assertThat(
              occurrences(template, LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE))
          .isEqualTo(1);
      assertThat(template)
          .endsWith(
              LaunchPromotionStatementV2.CONTRACT_V2_INSERT_1
                  + " "
                  + LaunchPromotionStatementV2.CONTRACT_V2_INSERT_2
                  + " "
                  + LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE
                  + " {해지·환불 고지}");
    }
  }

  @Test
  void 최초_구매_동의_템플릿은_확정_전문과_같고_전환_템플릿은_삽입_조각을_한_번만_가진다() {
    assertThat(LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2_TEMPLATE)
        .isEqualTo(LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2);
    assertThat(
            occurrences(
                LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2,
                LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE))
        .isEqualTo(1);
    assertThat(
            occurrences(
                LaunchPromotionStatementV2.RENEWAL_CONVERSION_CONSENT_V2_TEMPLATE,
                LaunchPromotionStatementV2.RENEWAL_CONVERSION_CONSENT_V2_INSERT))
        .isEqualTo(1);
  }

  @Test
  void 조립한_템플릿_해시를_고정한다() {
    assertThat(
            java.util.List.of(
                LaunchPromotionStatementV2.templateBodySha256(
                    LaunchPromotionStatementV2.CONTRACT_V2_TEMPLATE),
                LaunchPromotionStatementV2.templateBodySha256(
                    LaunchPromotionStatementV2.CONTRACT_V2_TEMPLATE_NO_FREE_MONTHS),
                LaunchPromotionStatementV2.templateBodySha256(
                    LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2_TEMPLATE),
                LaunchPromotionStatementV2.templateBodySha256(
                    LaunchPromotionStatementV2.RENEWAL_CONVERSION_CONSENT_V2_TEMPLATE)))
        .isEqualTo(
            java.util.List.of(
                "04add7f28a4d0d46ba0b530539bed506801fa4af7e74104c2dd83bd038c9f15e",
                "f70c514029b416b0a578b72402fe59d23d6b0af9b0469bfd28043b0bdb216cf7",
                "32113cd169069f6a986971580b5d17cf09fbf3e93f3ca48d98b1175ae02d2148",
                "39abf3c0b647d84b11ef16c9d22229807ba0233a4bfcbd492f6555a114e73ed4"));
  }

  @Test
  void V2_계약_문구에서_삽입_조각을_빼면_V1_문구와_같다() {
    for (int freeMonths : new int[] {3, 0}) {
      String v2 = contractV2(freeMonths);
      String inserted = "2027년 4월 20일";
      int start = v2.indexOf("정상 월 이용료의 첫 결제 예정일은");
      int end = v2.indexOf(NOTICE);
      assertThat(start).isPositive();
      String middle = v2.substring(start, end);
      assertThat(middle)
          .contains(LaunchPromotionStatementV2.CONTRACT_V2_INSERT_2)
          .endsWith(LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE + " ")
          .contains(inserted);
      assertThat(v2.substring(0, start) + v2.substring(end)).isEqualTo(contractV1(freeMonths));
    }
  }

  @Test
  void V2_전환_문구에서_삽입_문장을_빼면_V1_문구와_같다() {
    String v1 =
        LaunchPaidPromotionService.renewalConsentStatement(contract(3), "1.1", "국민카드", "1234");
    String v2 = renewalV2();
    String marker = NOTICE + " ";
    int start = v2.indexOf(marker) + marker.length();
    int end = v2.lastIndexOf("구독 구매 약관");

    assertThat(v2.substring(start, end))
        .startsWith("동의 기한은 2027년 4월 20일 10:00입니다. ")
        .endsWith(" 요금이 오르면 새로 동의를 받습니다. ");
    assertThat(v2.substring(0, start) + v2.substring(end)).isEqualTo(v1);
  }

  @Test
  void V2_최초_구매_동의_문구는_확정_전문에_값만_치환한_것이다() {
    String statement = consentV2(3);

    assertThat(statement)
        .startsWith("출시 유료 프로모션으로 개인 정액 요금제(업무 이용 정원 1명)의 첫 결제 조건에 동의합니다.")
        .contains("국민카드 카드 끝 4자리 1234로 19,500원(부가가치세 1,773원 포함, 정상 월 이용료 39,000원에서 50% 할인)")
        .contains("이어지는 3개월은 이용료를 청구하지 않으며")
        .contains("지금 승인한다고 가정하면 2027년 4월 20일이며")
        .contains(LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE)
        .contains(NOTICE + " 구독 구매 약관 1.1에 동의합니다.")
        .endsWith("구독 구매 약관 1.1에 동의합니다.");
    assertThat(
            occurrences(statement, LaunchPromotionStatementV2.FIRST_PAYMENT_FULL_REFUND_SENTENCE))
        .isEqualTo(1);
  }

  @Test
  void 최종_문구는_정규화되어_있고_남은_자리표시가_없다() {
    for (String statement :
        java.util.List.of(contractV2(3), contractV2(0), consentV2(3), renewalV2())) {
      assertThat(Normalizer.isNormalized(statement, Normalizer.Form.NFC)).isTrue();
      assertThat(statement).doesNotContain("\r").isEqualTo(statement.strip());
      assertThat(statement).doesNotContain("{").doesNotContain("}").doesNotContain("null");
    }
  }

  @Test
  void 저장하는_문구_해시는_치환한_최종_문구의_UTF8_sha256이고_템플릿_해시와_다르다() {
    String statement = consentV2(3);

    assertThat(FlatRateContractService.sha256(statement))
        .isEqualTo(
            java.util.HexFormat.of()
                .formatHex(sha256(statement.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    assertThat(FlatRateContractService.sha256(statement))
        .isNotEqualTo(
            LaunchPromotionStatementV2.templateBodySha256(
                LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2_TEMPLATE));
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void 카드사가_없으면_최초_구매_동의는_등록된_카드_끝_4자리로_치환한다() {
    for (String issuer : new String[] {null, "", "  "}) {
      String statement =
          LaunchPaidPromotionService.consentStatementV2(
              contract(3), "1.1", issuer, "1234", FIRST_NORMAL);

      assertThat(statement)
          .contains("첫 결제를 직접 승인하면 등록된 카드 끝 4자리 1234로 19,500원")
          .doesNotContain("null")
          .doesNotContain("  카드")
          .doesNotContain("{");
    }
    assertThat(consentV2(3)).contains("국민카드 카드 끝 4자리 1234로").doesNotContain("등록된 카드");
  }

  @Test
  void 카드사가_없으면_전환_동의는_등록한_카드_끝_4자리만_보인다() {
    for (String issuer : new String[] {null, "", "  "}) {
      String statement =
          LaunchPaidPromotionService.renewalConsentStatementV2(contract(3), "1.1", issuer, "1234");

      assertThat(statement)
          .contains("결제 수단은 등록한 카드(끝 4자리 1234)입니다.")
          .doesNotContain("null")
          .doesNotContain("(, ")
          .doesNotContain("{");
    }
    assertThat(renewalV2()).contains("결제 수단은 등록한 카드(국민카드, 끝 4자리 1234)입니다.");
  }

  @Test
  void 끝_네_자리를_모르면_동의_문구에_끝자리를_쓰지_않는다() {
    for (String last4 : new String[] {null, "159*", "1**4"}) {
      assertThat(
              LaunchPaidPromotionService.consentStatementV2(
                  contract(3), "1.1", "국민카드", last4, FIRST_NORMAL))
          .isEqualTo(consentV2(3).replace("국민카드 카드 끝 4자리 1234로", "국민카드 카드로"));
      assertThat(
              LaunchPaidPromotionService.consentStatementV2(
                  contract(3), "1.1", null, last4, FIRST_NORMAL))
          .isEqualTo(consentV2(3).replace("국민카드 카드 끝 4자리 1234로", "등록된 카드로"));
      assertThat(
              LaunchPaidPromotionService.renewalConsentStatementV2(
                  contract(3), "1.1", "국민카드", last4))
          .isEqualTo(renewalV2().replace("(국민카드, 끝 4자리 1234)", "(국민카드)"));
      assertThat(
              LaunchPaidPromotionService.renewalConsentStatementV2(contract(3), "1.1", null, last4))
          .isEqualTo(renewalV2().replace("(국민카드, 끝 4자리 1234)", ""));
      assertThat(
              LaunchPaidPromotionService.renewalConsentStatement(contract(3), "1.1", "국민카드", last4))
          .contains("결제 수단은 등록한 카드(국민카드)입니다.")
          .doesNotContain("끝 4자리");
    }
  }

  @Test
  void 카드사_치환은_템플릿_상수와_해시를_바꾸지_않는다() {
    String before =
        LaunchPromotionStatementV2.templateBodySha256(
            LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2_TEMPLATE);
    LaunchPaidPromotionService.consentStatementV2(contract(3), "1.1", null, "1234", FIRST_NORMAL);
    LaunchPaidPromotionService.renewalConsentStatementV2(contract(3), "1.1", null, "1234");

    assertThat(LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2_TEMPLATE)
        .contains("{카드사} 카드 끝 4자리 {끝 4자리}로");
    assertThat(LaunchPromotionStatementV2.RENEWAL_CONVERSION_CONSENT_V2_TEMPLATE)
        .contains("등록한 카드({카드사}, 끝 4자리 {끝 4자리})");
    assertThat(
            LaunchPromotionStatementV2.templateBodySha256(
                LaunchPromotionStatementV2.FIRST_PURCHASE_CONSENT_V2_TEMPLATE))
        .isEqualTo(before)
        .isEqualTo("32113cd169069f6a986971580b5d17cf09fbf3e93f3ca48d98b1175ae02d2148");
  }

  @Test
  void 최초_구매_동의_V2는_확정한_무료_기간_1개월과_3개월만_지원한다() {
    for (int freeMonths : new int[] {-1, 0, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13}) {
      assertThatThrownBy(() -> consentV2(freeMonths)).isInstanceOf(IllegalStateException.class);
    }
    assertThat(consentV2(1)).contains("이어지는 1개월은").doesNotContain("3개월", "{무료 개월}");
    assertThat(consentV2(3)).contains("이어지는 3개월은");
    assertThat(contractV2(1)).contains("이어지는 1개월은").doesNotContain("3개월", "{무료 개월}");
  }

  @Test
  void 계약_V2의_무료_0개월_분기는_그대로_두고_0개월_문장은_최초_구매_동의에_나오지_않는다() {
    assertThat(contractV2(0)).contains("첫 유료 1개월이 끝나면 이어서").doesNotContain("0개월");
    assertThat(contractV2(3)).contains("이어지는 3개월은");
    assertThat(LaunchPromotionStatementV2.supportsFirstPurchase(0)).isFalse();
  }

  @Test
  void 알_수_없는_자리표시는_예외로_드러난다() {
    assertThatThrownBy(() -> LaunchPromotionStatementV2.render("{없는 값}", Map.of()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void 체크_항목은_요청_종류별_코드와_확정_문구를_싣는다() {
    assertThat(LaunchPromotionStatementV2.firstPaymentChecks())
        .extracting("code", "text")
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                "CHECK_FIRST_PAYMENT_V2",
                "위 요금제, 첫 결제 금액, 무료 기간과 이후 정상 요금을 확인했고, 첫 결제를 승인하는 데 동의합니다."
                    + " 정상 요금 자동결제는 별도로 동의한 뒤에만 시작됨을 확인했습니다."),
            org.assertj.core.groups.Tuple.tuple(
                "CHECK_REFUND_TERMS_V2", "해지와 환불 조건(실제 결제한 금액 기준)을 확인했습니다."));
    assertThat(LaunchPromotionStatementV2.conversionChecks())
        .extracting("code", "text")
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                "CHECK_CONVERSION_V2", "전환일, 전환 전후 금액, 결제수단, 미동의·철회 시 처리를 확인하고 정상 요금 전환에 동의합니다."),
            org.assertj.core.groups.Tuple.tuple(
                "CHECK_REFUND_TERMS_V2", "해지와 환불 조건(실제 결제한 금액 기준)을 확인했습니다."));
  }
}
