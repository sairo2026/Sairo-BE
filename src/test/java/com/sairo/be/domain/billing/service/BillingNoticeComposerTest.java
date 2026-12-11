package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.billing.service.BillingNoticeComposer.BillingNotice;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BillingNoticeComposerTest {

  private static Map<String, String> allValues() {
    Map<String, String> values = new HashMap<>();
    for (String key :
        new String[] {
          "남은 기간",
          "사무소명",
          "무료 종료 일시",
          "금액",
          "인원",
          "첫 결제일",
          "청구일",
          "결제수단 등록 여부",
          "구독 구매 동의 여부",
          "결제 전 상태 종료 일시",
          "실패 사유",
          "제한 시작 일시",
          "종료 예정 일시",
          "반환 기간 종료 일시",
          "효력 일시",
          "현재 금액",
          "새 금액",
          "적용 청구 기간 시작 일시",
          "응답 기한",
          "보장 종료 일시",
          "결제 예정일",
          "카드사",
          "끝4자리",
          "지원 이메일",
          "요금제",
          "정원",
          "부가세",
          "약관 버전",
          "계약 확인 문구",
          "첫 결제 가능 일시",
          "무료 시작 일시",
          "정상 금액",
          "이용 시작 일시",
          "이용 종료 일시",
          "다음 결제일",
          "종료 일시"
        }) {
      values.put(key, "[" + key + "]");
    }
    return values;
  }

  @Test
  void 모든_값이_있으면_모든_템플릿이_빈_자리_없이_채워진다() {
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      BillingNotice notice = BillingNoticeComposer.compose(template, allValues());

      assertThat(notice.title()).as(template.name()).startsWith("[사이로] ").doesNotContain("{");
      assertThat(notice.emailBody()).as(template.name()).doesNotContain("{").doesNotContain("}");
      assertThat(notice.emailBody()).as(template.name()).endsWith("이 메일은 서비스 이용에 필요한 안내입니다.");
    }
  }

  @Test
  void 모든_값이_있으면_본문의_어떤_줄도_빠지지_않는다() {
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      BillingNotice notice = BillingNoticeComposer.compose(template, allValues());

      assertThat(notice.body().split("\n").length)
          .as(template.name())
          .isEqualTo(template.body().strip().split("\n").length);
      assertThat(notice.emailFooter().split("\n").length)
          .as(template.name())
          .isEqualTo(BillingNoticeTemplate.COMMON_FOOTER.strip().split("\n").length);
    }
  }

  @Test
  void 사건마다_메일_제목이_서로_다르다() {
    java.util.Map<String, java.util.List<String>> byTitle = new java.util.HashMap<>();
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      String title = BillingNoticeComposer.compose(template, allValues()).title();
      byTitle.computeIfAbsent(title, key -> new java.util.ArrayList<>()).add(template.name());
      assertThat(title).as(template.name()).isNotEqualTo("[사이로] 결제·환불 안내");
    }
    byTitle.values().removeIf(names -> names.size() == 1);
    assertThat(byTitle.values())
        .containsExactlyInAnyOrder(
            java.util.List.of("TRIAL_ENDING", "LAUNCH_TRIAL_ENDING"),
            java.util.List.of("PAYMENT_UPCOMING", "PAYMENT_UPCOMING_FLAT_RATE"));
  }

  @Test
  void 환불_검토_승인과_카드_승인_취소_완료는_다른_사실로_구분해_쓴다() {
    BillingNotice approved =
        BillingNoticeComposer.compose(BillingNoticeTemplate.REFUND_APPROVED, allValues());
    BillingNotice completed =
        BillingNoticeComposer.compose(BillingNoticeTemplate.REFUND_COMPLETED, allValues());

    assertThat(approved.body()).contains("아직 카드 승인 취소가 끝난 것은 아닙니다");
    assertThat(approved.title()).doesNotContain("취소가 완료");
    assertThat(completed.title()).contains("카드 승인 취소가 완료");
  }

  @Test
  void 결제_결과_확인_중과_무료_이용_시작_안내는_결제_완료로_읽히지_않는다() {
    BillingNotice pending =
        BillingNoticeComposer.compose(BillingNoticeTemplate.PAYMENT_RESULT_PENDING, allValues());
    BillingNotice free =
        BillingNoticeComposer.compose(BillingNoticeTemplate.FREE_PERIOD_STARTED, allValues());

    assertThat(pending.emailBody()).contains("완료된 것으로 처리하지 않습니다");
    assertThat(free.emailBody()).contains("자동으로 결제되거나 유료 구독으로 전환되지 않습니다");
    assertThat(free.title()).doesNotContain("결제가 완료");
  }

  @Test
  void 정액_결제_예정_안내는_고정_금액과_정원을_쓰고_인원_변동_문구가_없다() {
    BillingNotice notice =
        BillingNoticeComposer.compose(
            BillingNoticeTemplate.PAYMENT_UPCOMING_FLAT_RATE, allValues());

    assertThat(notice.body())
        .contains("[요금제] 정액 요금제(업무 이용 정원 [정원]명)")
        .contains("이용 인원이 바뀌어도 같습니다")
        .doesNotContain("금액이 달라질 수 있습니다");
  }

  @Test
  void 무료_종료_안내는_문서의_문장과_서비스_안_알림_문구를_그대로_쓴다() {
    BillingNotice notice =
        BillingNoticeComposer.compose(BillingNoticeTemplate.TRIAL_ENDING, allValues());

    assertThat(notice.title()).isEqualTo("[사이로] 무료 이용이 [남은 기간] 뒤 끝납니다");
    assertThat(notice.body())
        .startsWith("[사무소명] 대표님, 사이로 무료 이용이 [무료 종료 일시]에 끝납니다.\n")
        .contains("- 월 이용료 [금액]원(부가가치세 포함), 현재 이용 인원 [인원]명 기준\n")
        .contains("- 무료 이용 기간은 환불 대상이 아닙니다\n")
        .contains("준비 상태 [결제수단 등록 여부], [구독 구매 동의 여부]");
    assertThat(notice.actionLabel()).isEqualTo("구독 화면 열기");
    assertThat(notice.inAppText()).isEqualTo("무료 이용이 [남은 기간] 뒤 끝납니다. 구독 화면에서 결제 준비를 확인해 주세요.");
    assertThat(notice.emailFooter())
        .isEqualTo(
            "보낸 곳 사이로(SAIRO) 대표 김태환 / 사업자등록번호 704-16-02872 / 문의 [지원 이메일]\n"
                + "이 메일은 서비스 이용에 필요한 안내입니다.");
  }

  @Test
  void 값이_없는_문장과_줄은_빼고_보낸다() {
    Map<String, String> values = allValues();
    values.remove("첫 결제일");
    values.remove("결제수단 등록 여부");
    values.remove("지원 이메일");

    BillingNotice notice =
        BillingNoticeComposer.compose(BillingNoticeTemplate.TRIAL_ENDING, values);

    assertThat(notice.body())
        .doesNotContain("첫 결제 예정")
        .doesNotContain("준비 상태")
        .contains("결제수단과 구독 구매 동의가 준비되어 있어야 첫 결제가 진행됩니다.")
        .contains("- 무료 이용 기간은 환불 대상이 아닙니다");
    assertThat(notice.emailFooter()).isEqualTo("이 메일은 서비스 이용에 필요한 안내입니다.");
  }

  @Test
  void 제목에_쓰는_값이_없으면_보내지_않는다() {
    Map<String, String> values = allValues();
    values.remove("남은 기간");

    assertThatThrownBy(
            () -> BillingNoticeComposer.compose(BillingNoticeTemplate.TRIAL_ENDING, values))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void 가격_인상_안내는_응답_기한_재안내_문장을_포함하고_인하_안내는_동의를_요구하지_않는다() {
    BillingNotice increase =
        BillingNoticeComposer.compose(BillingNoticeTemplate.PRICE_INCREASE, allValues());
    BillingNotice decrease =
        BillingNoticeComposer.compose(BillingNoticeTemplate.PRICE_DECREASE_OR_SAME, allValues());

    assertThat(increase.body())
        .contains("- 응답 기한 [응답 기한]")
        .contains("동의하지 않거나 응답 기한까지 응답하지 않으면")
        .contains("응답 기한 14일 전, 7일 전, 1일 전에 같은 내용을 다시 보내 드립니다.");
    assertThat(increase.actionLabel()).isEqualTo("안내 확인하고 응답하기");
    assertThat(decrease.body()).endsWith("따로 하실 일은 없습니다.");
  }

  @Test
  void 미납_안내는_제한_시작과_종료_일시를_채운다() {
    BillingNotice suspension =
        BillingNoticeComposer.compose(BillingNoticeTemplate.SUSPENSION_STARTED, allValues());
    BillingNotice ended =
        BillingNoticeComposer.compose(BillingNoticeTemplate.SUBSCRIPTION_ENDED_UNPAID, allValues());

    assertThat(suspension.title()).isEqualTo("[사이로] 미납으로 업무 입력이 제한됩니다");
    assertThat(suspension.body())
        .contains("[제한 시작 일시]부터 자료 조회와 내보내기, 계정 관리, 결제, 해지만 할 수 있습니다.")
        .contains("[종료 예정 일시]까지 결제하지 않으면 미납 청구를 취소하고 구독이 종료됩니다.");
    assertThat(ended.body()).contains("종료 후 30일 동안([반환 기간 종료 일시]까지)");
  }

  @Test
  void 알림_공백을_메우는_새_안내는_사실만_쓰고_빠진_값은_문장째_뺀다() {
    BillingNotice failed =
        BillingNoticeComposer.compose(
            BillingNoticeTemplate.TRIAL_ENDED_PAYMENT_FAILED, allValues());
    BillingNotice revoked =
        BillingNoticeComposer.compose(BillingNoticeTemplate.CANCELLATION_REVOKED, allValues());
    BillingNotice reconfirm =
        BillingNoticeComposer.compose(
            BillingNoticeTemplate.PURCHASE_CONSENT_RECONFIRM, allValues());

    assertThat(failed.title()).isEqualTo("[사이로] 결제가 완료되지 않아 체험이 종료되었습니다");
    assertThat(failed.body()).contains("실패 사유 [실패 사유].").contains("([반환 기간 종료 일시]까지)");
    assertThat(revoked.title()).isEqualTo("[사이로] 해지 예약이 취소되었습니다");
    assertThat(reconfirm.title()).isEqualTo("[사이로] 구독 구매 동의를 다시 해 주세요");
    assertThat(reconfirm.inAppText()).contains("구독 구매 동의를 다시 해 주세요");

    java.util.Map<String, String> noReason = allValues();
    noReason.remove("실패 사유");
    assertThat(
            BillingNoticeComposer.compose(
                    BillingNoticeTemplate.TRIAL_ENDED_PAYMENT_FAILED, noReason)
                .body())
        .doesNotContain("실패 사유");
  }
}
