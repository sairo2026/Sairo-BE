package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.service.BillingNoticeFacts.PaymentContext;
import com.sairo.be.global.config.CompanyProperties;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeDirectory;
import com.sairo.be.global.port.OfficeDirectory.OfficeSummary;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BillingNoticeDispatcherEmailTest {

  private static final long OFFICE = 11L;
  private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
  private static final Instant END = Instant.parse("2027-01-01T00:00:00Z");

  private NotificationPublisher publisher;
  private BillingNoticeFacts facts;
  private BillingNoticeDispatcher dispatcher;

  @BeforeEach
  void setUp() {
    publisher = mock(NotificationPublisher.class);
    OfficeDirectory offices = mock(OfficeDirectory.class);
    when(offices.find(OFFICE)).thenReturn(Optional.of(new OfficeSummary(OFFICE, "샘플 사무소", null)));
    facts = mock(BillingNoticeFacts.class);
    CompanyProperties company =
        new CompanyProperties(
            "상호", "대표", "000-00-00000", "주소", null, null, "help@example.invalid", null, null);
    dispatcher = new BillingNoticeDispatcher(publisher, offices, facts, company);
    when(publisher.publishToOwners(eq(OFFICE), any())).thenReturn(List.of(1L));
  }

  private Notice published() {
    ArgumentCaptor<Notice> captor = ArgumentCaptor.forClass(Notice.class);
    verify(publisher).publishToOwners(eq(OFFICE), captor.capture());
    return captor.getValue();
  }

  private static PaymentContext context(
      boolean first, Instant freeEndsAt, Long normalAmount, boolean cancelling) {
    return new PaymentContext(
        first, "팀 요금제", 5, "샘플카드", "1234", freeEndsAt, normalAmount, cancelling, false);
  }

  @Test
  void 알림함_문구와_메일은_같은_안내에서_만들어_사건_코드_제목_본문이_함께_남는다() {
    when(facts.payment(OFFICE, 1L, 2L)).thenReturn(context(true, null, null, false));

    dispatcher.paymentSucceeded(OFFICE, 1L, 2L, 33_000L, START, END);

    Notice notice = published();
    assertThat(notice.type()).isEqualTo("PAYMENT");
    assertThat(notice.eventCode()).isEqualTo("PAYMENT_SUCCEEDED_FIRST");
    assertThat(notice.emailSubject()).isEqualTo("[사이로] 첫 결제가 완료되었습니다");
    assertThat(notice.message()).startsWith("첫 결제 33,000원이 완료되었습니다.");
    assertThat(notice.emailBody())
        .contains("샘플 사무소 대표님")
        .contains("결제 금액 33,000원")
        .contains("요금제 팀 요금제(업무 이용 정원 5명)")
        .contains("결제수단 샘플카드 끝자리 1234")
        .contains("다음 결제 예정일")
        .contains("문의 help@example.invalid")
        .doesNotContain("{")
        .doesNotContain("정상 월 이용료");
  }

  @Test
  void 무료기간_혜택이_있는_첫_결제는_정상가_전환_조건을_밝히고_동의_없이는_청구하지_않는다고_쓴다() {
    Instant freeEnds = Instant.parse("2027-02-01T00:00:00Z");
    when(facts.payment(OFFICE, 1L, 2L)).thenReturn(context(true, freeEnds, 33_000L, false));

    dispatcher.paymentSucceeded(OFFICE, 1L, 2L, 16_500L, START, END);

    Notice notice = published();
    assertThat(notice.eventCode()).isEqualTo("PAYMENT_SUCCEEDED_FIRST");
    assertThat(notice.emailBody())
        .contains("결제 금액 16,500원")
        .contains("이후 무료 이용 기간")
        .contains("정상 월 이용료 33,000원")
        .contains("정상가 전환에 동의해야")
        .contains("정상 요금은 청구하지 않습니다")
        .doesNotContain("다음 결제 예정일");
  }

  @Test
  void 갱신_결제는_갱신_제목을_쓰고_해지_예약이면_다음_결제일을_쓰지_않는다() {
    when(facts.payment(OFFICE, 1L, 2L)).thenReturn(context(false, null, null, true));

    dispatcher.paymentSucceeded(OFFICE, 1L, 2L, 33_000L, START, END);

    Notice notice = published();
    assertThat(notice.eventCode()).isEqualTo("PAYMENT_SUCCEEDED_RENEWAL");
    assertThat(notice.emailSubject()).isEqualTo("[사이로] 구독 갱신 결제가 완료되었습니다");
    assertThat(notice.emailBody()).doesNotContain("다음 결제 예정일");
  }

  @Test
  void 결제_결과_확인_중_안내는_완료로_표현하지_않는다() {
    dispatcher.paymentResultPending(OFFICE, 33_000L);

    Notice notice = published();
    assertThat(notice.eventCode()).isEqualTo("PAYMENT_RESULT_PENDING");
    assertThat(notice.emailSubject()).isEqualTo("[사이로] 결제 결과를 확인하고 있습니다");
    assertThat(notice.emailBody()).contains("결제가 완료된 것으로 처리하지 않습니다").doesNotContain("완료되었습니다");
  }

  @Test
  void 무료_이용_시작_안내는_결제_없음과_자동_전환_없음을_밝힌다() {
    when(facts.planDisplayName("TEAM")).thenReturn(Optional.of("팀 요금제"));

    dispatcher.freePeriodStarted(OFFICE, "TEAM", 5, 33_000L, START, END);

    Notice notice = published();
    assertThat(notice.eventCode()).isEqualTo("FREE_PERIOD_STARTED");
    assertThat(notice.emailBody())
        .contains("무료 기간에는 결제가 없고")
        .contains("자동으로 결제되거나 유료 구독으로 전환되지 않습니다")
        .contains("정상 월 이용료 33,000원")
        .doesNotContain("결제가 완료");
  }

  @Test
  void 계약_확정과_신청_접수는_제목이_다르고_저장된_문구를_그대로_싣는다() {
    dispatcher.contractConfirmed(OFFICE, true, "팀 요금제", 5, 33_000L, 3_000L, END, "v7", "저장된 문구");

    Notice requested = published();
    assertThat(requested.eventCode()).isEqualTo("PURCHASE_REQUESTED");
    assertThat(requested.emailSubject()).isEqualTo("[사이로] 유료 이용 신청이 접수되었습니다");
    assertThat(requested.emailBody()).contains("저장된 문구").contains("부가가치세 3,000원");
    assertThat(requested.message()).contains("이 신청만으로 결제가 실행되지는 않습니다");
  }

  @Test
  void 전액_환불_종료_안내는_종료와_정상_요금_미청구를_알린다() {
    dispatcher.subscriptionEndedByFullRefund(OFFICE);

    Notice notice = published();
    assertThat(notice.eventCode()).isEqualTo("SUBSCRIPTION_ENDED_BY_FULL_REFUND");
    assertThat(notice.emailSubject()).isEqualTo("[사이로] 전액 환불로 구독이 종료되었습니다");
    assertThat(notice.emailBody()).contains("샘플 사무소").contains("정상 요금은 청구하지 않습니다");
  }
}
