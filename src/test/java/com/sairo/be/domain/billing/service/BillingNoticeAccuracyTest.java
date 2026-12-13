package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.service.BillingNoticeComposer.BillingNotice;
import com.sairo.be.domain.legal.service.CompanyMailIdentity;
import com.sairo.be.global.config.CompanyProperties;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class BillingNoticeAccuracyTest {

  private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]+)}");

  private static Map<String, String> sentinel() {
    Map<String, String> values = new HashMap<>();
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      for (String text :
          new String[] {
            template.title(),
            template.body(),
            template.inAppText() == null ? "" : template.inAppText(),
            BillingNoticeTemplate.COMMON_FOOTER
          }) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) {
          values.put(matcher.group(1), "<" + matcher.group(1) + ">");
        }
      }
    }
    return values;
  }

  private static BillingNotice compose(BillingNoticeTemplate template) {
    return BillingNoticeComposer.compose(template, sentinel());
  }

  private static List<String> texts(BillingNoticeTemplate template) {
    List<String> all = new ArrayList<>();
    all.add(template.title());
    all.add(template.body());
    if (template.inAppText() != null) {
      all.add(template.inAppText());
    }
    return all;
  }

  @Test
  void 가격과_일시는_템플릿에_숫자로_박혀_있지_않고_모두_자리표시자로_채운다() {
    Pattern hardcodedMoney = Pattern.compile("\\d[\\d,]*\\s*원");
    Pattern hardcodedDate = Pattern.compile("\\d{4}[-.년]\\s*\\d{1,2}");
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      for (String text : texts(template)) {
        assertThat(hardcodedMoney.matcher(text).find()).as(template.name() + ": " + text).isFalse();
        assertThat(hardcodedDate.matcher(text).find()).as(template.name() + ": " + text).isFalse();
      }
    }
  }

  @Test
  void 회사_정보는_템플릿에_상수로_박혀_있지_않고_보낸_곳_자리표시자로만_채운다() {
    assertThat(BillingNoticeTemplate.COMMON_FOOTER)
        .contains("{발신자 정보}")
        .doesNotContainPattern("\\d{3}-\\d{2}-\\d{5}")
        .doesNotContain("대표 ");
  }

  @Test
  void 보낸_곳_문구는_게시된_회사_정보_값으로_만들고_빠진_값만_뺀다() {
    assertThat(CompanyMailIdentity.compose("가상상호", "가상대표", "000-00-00000", "help@example.invalid"))
        .contains("가상상호 대표 가상대표 / 사업자등록번호 000-00-00000 / 문의 help@example.invalid");
    assertThat(CompanyMailIdentity.compose("가상상호", "가상대표", "000-00-00000", " "))
        .contains("가상상호 대표 가상대표 / 사업자등록번호 000-00-00000");
    assertThat(CompanyMailIdentity.compose(null, null, null, null)).isEmpty();
    assertThat(
            CompanyMailIdentity.fromProperties(
                new CompanyProperties(
                    "가상상호",
                    "가상대표",
                    "000-00-00000",
                    "주소",
                    null,
                    null,
                    "a@example.invalid",
                    null,
                    null)))
        .contains("가상상호 대표 가상대표 / 사업자등록번호 000-00-00000 / 문의 a@example.invalid");
  }

  @Test
  void 정상가_전환_동의가_없으면_정상_요금을_청구하지_않고_구독이_끝난다고_쓰고_결제가_확정됐다고_쓰지_않는다() {
    for (BillingNoticeTemplate template :
        List.of(
            BillingNoticeTemplate.LAUNCH_RENEWAL_CONSENT,
            BillingNoticeTemplate.LAUNCH_RENEWAL_ENDED,
            BillingNoticeTemplate.PAYMENT_SUCCEEDED_FIRST)) {
      String body = compose(template).body();
      assertThat(body).as(template.name()).contains("정상 요금").contains("청구하지");
      assertThat(body).as(template.name()).doesNotContain("정상 요금이 결제되었습니다");
    }
    assertThat(compose(BillingNoticeTemplate.LAUNCH_RENEWAL_CONSENT).body())
        .contains("미동의, 철회 또는 해지 시 무료 이용 종료와 함께 구독이 끝나며");
    assertThat(compose(BillingNoticeTemplate.LAUNCH_RENEWAL_ENDED).body())
        .contains("최초 정상가 전환 동의가 없어서 구독을 종료했으며 정상 요금은 청구하지 않았습니다");
  }

  @Test
  void 첫_결제_완료_안내는_정상가_전환에_동의가_필요하다고_밝히고_자동_전환이라고_쓰지_않는다() {
    String body = compose(BillingNoticeTemplate.PAYMENT_SUCCEEDED_FIRST).body();

    assertThat(body)
        .contains("무료 종료 전에 구독 화면에서 정상가 전환에 동의해야 하며")
        .contains("동의가 없으면 무료 이용 종료일에 구독이 종료되고 정상 요금은 청구하지 않습니다")
        .doesNotContain("자동으로 전환")
        .doesNotContain("자동 전환됩니다");
  }

  @Test
  void 출시_무료_이용_안내는_자동_결제나_자동_전환이_없다고_쓴다() {
    for (BillingNoticeTemplate template :
        List.of(
            BillingNoticeTemplate.FREE_PERIOD_STARTED, BillingNoticeTemplate.LAUNCH_TRIAL_ENDING)) {
      assertThat(compose(template).body())
          .as(template.name())
          .contains("자동으로 결제되거나 유료 구독으로 전환되지 않습니다")
          .doesNotContain("자동결제 구독으로 전환됩니다");
    }
  }

  @Test
  void 계약_확정과_신청_접수_안내는_결제가_실행됐다고_쓰지_않는다() {
    for (BillingNoticeTemplate template :
        List.of(
            BillingNoticeTemplate.CONTRACT_CONFIRMED, BillingNoticeTemplate.PURCHASE_REQUESTED)) {
      BillingNotice notice = compose(template);
      assertThat(notice.body())
          .as(template.name())
          .doesNotContain("결제되었습니다")
          .doesNotContain("결제가 완료")
          .doesNotContain("청구되었습니다");
      assertThat(notice.inAppText()).as(template.name()).contains("결제가 실행되지는 않습니다");
    }
    assertThat(compose(BillingNoticeTemplate.CONTRACT_CONFIRMED).body())
        .contains("첫 결제를 승인할 수 있는 시점");
  }

  @Test
  void 환불_승인_안내는_카드_승인_취소가_끝나지_않았다고_밝히고_완료는_완료_안내만_쓴다() {
    BillingNotice approved = compose(BillingNoticeTemplate.REFUND_APPROVED);
    assertThat(approved.title()).isEqualTo("[사이로] 환불이 승인되었습니다");
    assertThat(approved.body())
        .contains("아직 카드 승인 취소가 끝난 것은 아닙니다")
        .doesNotContain("취소가 완료")
        .doesNotContain("환불이 완료");
    assertThat(approved.inAppText()).contains("아직 카드 승인 취소가 끝난 것은 아닙니다").doesNotContain("취소가 완료");

    BillingNotice completed = compose(BillingNoticeTemplate.REFUND_COMPLETED);
    assertThat(completed.title()).contains("카드 승인 취소가 완료되었습니다");
    assertThat(completed.body()).contains("카드 승인 취소가 완료되었습니다");

    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      if (template == BillingNoticeTemplate.REFUND_COMPLETED) {
        continue;
      }
      assertThat(compose(template).title()).as(template.name()).doesNotContain("카드 승인 취소가 완료되었습니다");
    }
  }

  @Test
  void 환불_접수와_거절_안내는_환불이_이루어졌다고_쓰지_않는다() {
    assertThat(compose(BillingNoticeTemplate.REFUND_RECEIVED).body())
        .doesNotContain("승인 취소가 완료")
        .doesNotContain("환불되었습니다");
    assertThat(compose(BillingNoticeTemplate.REFUND_REJECTED).body())
        .doesNotContain("승인 취소가 완료")
        .doesNotContain("환불되었습니다");
  }

  @Test
  void 결제_결과_미확인_안내는_결제가_완료된_것으로_처리하지_않는다고_밝힌다() {
    assertThat(compose(BillingNoticeTemplate.PAYMENT_RESULT_PENDING).body())
        .contains("결제가 완료된 것으로 처리하지 않습니다")
        .doesNotContain("결제가 완료되었습니다");
  }

  @Test
  void 결제_완료_표현은_결제_성공_안내에만_쓴다() {
    List<BillingNoticeTemplate> allowed =
        List.of(
            BillingNoticeTemplate.PAYMENT_SUCCEEDED_FIRST,
            BillingNoticeTemplate.PAYMENT_SUCCEEDED_RENEWAL);
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      if (allowed.contains(template)) {
        continue;
      }
      for (String text : texts(template)) {
        assertThat(text).as(template.name()).doesNotContain("결제가 완료되었습니다").doesNotContain("결제가 확정");
      }
    }
  }

  @Test
  void 안내문의_보관_기간과_예고_일수는_서버_정책_상수와_같다() {
    assertThat(BillingPeriods.RETURN_PERIOD.toDays()).isEqualTo(30);
    assertThat(BillingPeriods.PRE_PAYMENT_LIMIT.toDays()).isEqualTo(30);
    assertThat(PlanNoticeJobService.PAYMENT_NOTICE_BEFORE.toDays()).isEqualTo(7);
    assertThat(PlanNoticeJobService.GUARANTEE_NOTICE_BEFORE.toDays()).isEqualTo(45);
    assertThat(compose(BillingNoticeTemplate.SUBSCRIPTION_ENDED_UNPAID).body())
        .contains("종료 후 30일 동안");
    assertThat(compose(BillingNoticeTemplate.TRIAL_ENDED_PAYMENT_NEEDED).body())
        .contains("종료 후에는 30일 동안");
    assertThat(compose(BillingNoticeTemplate.LAUNCH_TRIAL_ENDING).body())
        .contains("무료 종료 뒤 30일 안에");
  }

  @Test
  void 안내문에_쓴_일수는_정해진_정책_일수만이다() {
    Pattern days = Pattern.compile("(\\d+)\\s*일");
    List<String> allowed = List.of("1", "7", "14", "30");
    for (BillingNoticeTemplate template : BillingNoticeTemplate.values()) {
      for (String text : texts(template)) {
        Matcher matcher = days.matcher(text);
        while (matcher.find()) {
          assertThat(allowed).as(template.name() + ": " + text).contains(matcher.group(1));
        }
      }
    }
  }
}
