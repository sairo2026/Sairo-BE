package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.service.SystemJobFailure;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.ops.repository.OpsContentRepository;
import com.sairo.be.domain.ops.repository.OpsContentRepository.UpcomingTerms;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TermsEffectiveNoticeServiceTest {

  private static final Instant EFFECTIVE = Instant.parse("2026-12-15T15:00:00Z");
  private static final Instant NOW = EFFECTIVE.minus(Duration.ofDays(14));

  private OpsContentRepository repository;
  private NotificationPublisher publisher;
  private SystemJobRunService jobRunService;
  private TermsEffectiveNoticeService service;

  @BeforeEach
  void setUp() {
    repository = mock(OpsContentRepository.class);
    publisher = mock(NotificationPublisher.class);
    jobRunService = mock(SystemJobRunService.class);
    when(jobRunService.runOnce(any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(4).run();
              return true;
            });
    service = new TermsEffectiveNoticeService(repository, publisher, jobRunService);
  }

  private static UpcomingTerms terms(String code, boolean reconsent) {
    return new UpcomingTerms(code, "1.1", EFFECTIVE, reconsent, "문구를 실제 처리에 맞게 고쳤습니다.");
  }

  @Test
  void 사전_안내는_별도로_승인한_뒤에만_시작한다() {
    var notices = mock(TermsEffectiveNoticeService.class);
    var clock = Clock.fixed(EFFECTIVE.minus(Duration.ofMinutes(40)), ZoneOffset.UTC);
    new TermsEffectiveNoticeScheduler(notices, clock, false).runTos12();
    verifyNoInteractions(notices);
    new TermsEffectiveNoticeScheduler(notices, clock, true).runTos12();
    verify(notices).sendTos12Due(clock.instant());
  }

  @Test
  void 이용약관_1_2_작업이_실패하면_롤백을_위해_예외를_올린다() {
    String key = "terms-effective-notice:TOS:1.2";
    Instant now = EFFECTIVE.minus(Duration.ofMinutes(40));
    when(repository.upcomingTerms(now, now.plus(Duration.ofDays(14))))
        .thenReturn(List.of(new UpcomingTerms("TOS", "1.2", EFFECTIVE, false, "고지 시험 문구")));
    doReturn(false).when(jobRunService).runOnce(any(), any(), eq(key), any(), any());
    when(jobRunService.statusOf(key)).thenReturn(Optional.of("FAILED"));

    assertThatThrownBy(() -> service.sendTos12Due(now)).isInstanceOf(SystemJobFailure.class);
    verifyNoInteractions(publisher);
  }

  @Test
  void 이용약관_1_2는_승인된_고지_시각보다_먼저_발송하지_않고_배치에서_다시_찾는다() {
    var scheduled = new UpcomingTerms("TOS", "1.2", EFFECTIVE, false, "고지 시험 문구");
    Instant opens = EFFECTIVE.minus(Duration.ofMinutes(40));
    Instant early = opens.minusSeconds(1);
    Instant catchUp = opens.plus(Duration.ofMinutes(5));
    when(repository.upcomingTerms(early, early.plus(Duration.ofDays(14))))
        .thenReturn(List.of(scheduled));
    when(repository.upcomingTerms(catchUp, catchUp.plus(Duration.ofDays(14))))
        .thenReturn(List.of(scheduled));
    when(repository.activeUserIds()).thenReturn(List.of(7L));

    service.sendDue(early);
    service.sendDue(catchUp);
    service.sendTos12Due(early);
    verify(publisher, never()).publish(any());

    service.sendTos12Due(catchUp);
    var captor = ArgumentCaptor.forClass(Notice.class);
    verify(publisher).publish(captor.capture());
    assertThat(captor.getValue().eventCode()).isEqualTo("TERMS_EFFECTIVE_TOS");
  }

  @Test
  void 이용약관_새_버전은_모든_회원에게_약관_변경_알림을_남긴다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE)).thenReturn(List.of(terms("TOS", false)));
    when(repository.activeUserIds()).thenReturn(List.of(7L, 8L));

    service.sendDue(NOW);

    ArgumentCaptor<Notice> captor = ArgumentCaptor.forClass(Notice.class);
    verify(publisher, org.mockito.Mockito.times(2)).publish(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(Notice::recipientUserId, Notice::type, Notice::targetType)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(7L, "TERMS_CHANGED", "NONE"),
            org.assertj.core.groups.Tuple.tuple(8L, "TERMS_CHANGED", "NONE"));
    assertThat(captor.getValue().message())
        .isEqualTo("2026년 12월 16일부터 사이로 이용약관이 바뀝니다. 주요 변경 내용 문구를 실제 처리에 맞게 고쳤습니다.");
    verify(publisher, never()).publishToOwners(any(), any());
    assertThat(captor.getValue().emailSubject()).isEqualTo("[사이로] 이용약관 변경 안내");
    assertThat(captor.getValue().eventCode()).isEqualTo("TERMS_EFFECTIVE_TOS");
    assertThat(captor.getValue().emailBody()).startsWith(captor.getValue().message());
  }

  @Test
  void 약관_종류와_재동의_여부마다_메일_제목이_다르다() {
    assertThat(TermsEffectiveNoticeService.subject(terms("TOS", true)))
        .isEqualTo("[사이로] 이용약관 변경에 따른 재동의 안내");
    assertThat(TermsEffectiveNoticeService.subject(terms("PRIVACY", false)))
        .isEqualTo("[사이로] 개인정보처리방침 변경 안내");
    assertThat(TermsEffectiveNoticeService.subject(terms("SUBSCRIPTION_PURCHASE", true)))
        .isEqualTo("[사이로] 구독·결제 약관 변경에 따른 재동의 안내");
    assertThat(TermsEffectiveNoticeService.subject(terms("SUBSCRIPTION_PURCHASE", false)))
        .isEqualTo("[사이로] 구독·결제 약관 변경 안내");
  }

  @Test
  void 재동의가_필요한_구독_구매_약관_새_버전은_끝나지_않은_구독의_대표에게_동의_다시_안내를_남긴다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE))
        .thenReturn(List.of(terms("SUBSCRIPTION_PURCHASE", true)));
    when(repository.officeIdsWithOpenSubscription()).thenReturn(List.of(3L));

    service.sendDue(NOW);

    ArgumentCaptor<Notice> captor = ArgumentCaptor.forClass(Notice.class);
    verify(publisher).publishToOwners(eq(3L), captor.capture());
    assertThat(captor.getValue().type()).isEqualTo("PLAN_CHANGED");
    assertThat(captor.getValue().targetType()).isEqualTo("SUBSCRIPTION");
    assertThat(captor.getValue().message())
        .startsWith("2026년 12월 16일부터 구독·결제 약관이 바뀝니다. 바뀌는 내용 문구를 실제 처리에 맞게 고쳤습니다.")
        .contains("구독 구매 동의를 다시 해 주세요")
        .contains("다음 갱신 결제가 진행되지 않습니다");
    verify(publisher, never()).publish(any());
  }

  @Test
  void 재동의가_필요_없는_구독_구매_약관_새_버전은_기존_동의가_유지된다고_안내한다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE))
        .thenReturn(List.of(terms("SUBSCRIPTION_PURCHASE", false)));
    when(repository.officeIdsWithOpenSubscription()).thenReturn(List.of(3L));

    service.sendDue(NOW);

    ArgumentCaptor<Notice> captor = ArgumentCaptor.forClass(Notice.class);
    verify(publisher).publishToOwners(eq(3L), captor.capture());
    assertThat(captor.getValue().message())
        .startsWith("2026년 12월 16일부터 구독·결제 약관이 바뀝니다. 바뀌는 내용 문구를 실제 처리에 맞게 고쳤습니다.")
        .contains("이미 받은 구독 구매 동의는 그대로 유지되며 다음 갱신 결제도 그대로 진행됩니다")
        .doesNotContain("동의를 다시 해 주세요")
        .doesNotContain("진행되지 않습니다");
  }

  @Test
  void 알림은_약관_코드와_버전마다_한_번의_멱등키로_실행하고_기준_시각은_시행_14일_전이다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE)).thenReturn(List.of(terms("PRIVACY", true)));
    when(repository.activeUserIds()).thenReturn(List.of());

    service.sendDue(NOW);

    verify(jobRunService)
        .runOnce(
            eq("terms-effective-notice"),
            eq(null),
            eq("terms-effective-notice:PRIVACY:1.1"),
            eq(NOW),
            any());
  }

  @Test
  void 시행까지_14일보다_많이_남은_행은_조회_범위에_들어오지_않아_아무것도_보내지_않는다() {
    when(repository.upcomingTerms(NOW.minusSeconds(1), EFFECTIVE.minusSeconds(1)))
        .thenReturn(List.of());

    service.sendDue(NOW.minusSeconds(1));

    verify(jobRunService, never()).runOnce(any(), any(), any(), any(), any());
  }

  @Test
  void 개인정보처리방침_안내는_바뀌는_내용을_알린다() {
    assertThat(TermsEffectiveNoticeService.message(terms("PRIVACY", false)))
        .isEqualTo("2026년 12월 16일부터 개인정보처리방침이 바뀝니다. 바뀌는 내용 문구를 실제 처리에 맞게 고쳤습니다.");
  }

  @Test
  void 재동의가_필요한_이용약관_안내에는_동의_안내가_붙는다() {
    assertThat(TermsEffectiveNoticeService.message(terms("TOS", true)))
        .contains("시행 후 첫 로그인 때 변경 내용을 확인하고 동의해 주세요");
  }

  @Test
  void 같은_버전과_시행일의_게시_시점_안내가_이미_잡혔으면_시행_전_안내를_보내지_않는다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE)).thenReturn(List.of(terms("TOS", false)));
    org.mockito.Mockito.doReturn(false)
        .when(jobRunService)
        .runOnce(eq("terms-notice-event"), any(), any(), any(), any());
    when(jobRunService.statusOf(any())).thenReturn(java.util.Optional.of("SUCCESS"));

    service.sendDue(NOW);

    verify(publisher, never()).publish(any());
  }

  @Test
  void 선점한_쪽이_실패로_남았으면_다음_주기에_다시_하도록_실패로_남긴다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE)).thenReturn(List.of(terms("TOS", false)));
    org.mockito.Mockito.doReturn(false)
        .when(jobRunService)
        .runOnce(eq("terms-notice-event"), any(), any(), any(), any());
    when(jobRunService.statusOf(any())).thenReturn(java.util.Optional.of("FAILED"));

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.sendDue(NOW))
        .isInstanceOf(com.sairo.be.domain.billing.service.SystemJobFailure.class);
  }

  @Test
  void 같은_사건의_선점_키는_문서_종류와_버전과_시행일로_정한다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE)).thenReturn(List.of(terms("TOS", false)));
    when(repository.activeUserIds()).thenReturn(List.of(7L));

    service.sendDue(NOW);

    verify(jobRunService)
        .runOnce(
            eq("terms-notice-event"),
            any(),
            eq("terms-notice-event:TERMS:1.1:2026-12-16"),
            any(),
            any());
  }

  @Test
  void 구독_구매_약관은_게시_시점_안내가_없어_선점_키를_쓰지_않는다() {
    when(repository.upcomingTerms(NOW, EFFECTIVE))
        .thenReturn(List.of(terms("SUBSCRIPTION_PURCHASE", true)));
    when(repository.officeIdsWithOpenSubscription()).thenReturn(List.of(3L));

    service.sendDue(NOW);

    verify(jobRunService, never()).runOnce(eq("terms-notice-event"), any(), any(), any(), any());
    verify(publisher).publishToOwners(eq(3L), any());
  }
}
