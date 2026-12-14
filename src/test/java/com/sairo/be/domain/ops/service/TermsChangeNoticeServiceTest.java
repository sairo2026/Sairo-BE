package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.ops.repository.OpsContentRepository;
import com.sairo.be.domain.ops.repository.OpsContentRepository.PolicyRow;
import com.sairo.be.global.port.NotificationPublisher;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TermsChangeNoticeServiceTest {

  private static final Instant EFFECTIVE = Instant.parse("2026-12-01T00:00:00Z");

  private static PolicyRow policy(String docType, boolean requiresConsent) {
    return policy(docType, requiresConsent, "2026-12-01");
  }

  private static PolicyRow policy(String docType, boolean requiresConsent, String version) {
    return new PolicyRow(
        1L,
        docType,
        version,
        "PUBLISHED",
        "본문",
        "수신 동의 항목 정리",
        null,
        requiresConsent,
        EFFECTIVE,
        EFFECTIVE,
        1L,
        2L,
        1L);
  }

  @Test
  void 동의가_필요한_약관_변경은_동의_안내가_붙는다() {
    assertThat(TermsChangeNoticeService.message(policy("TERMS", true)))
        .startsWith("2026년 12월 1일부터 사이로 이용약관이 바뀝니다. 주요 변경 내용 수신 동의 항목 정리.")
        .contains("시행 후 첫 로그인 때 변경 내용을 확인하고 동의해 주세요");
  }

  @Test
  void 동의가_필요하지_않은_약관_변경에는_동의_안내가_없다() {
    assertThat(TermsChangeNoticeService.message(policy("TERMS", false)))
        .isEqualTo("2026년 12월 1일부터 사이로 이용약관이 바뀝니다. 주요 변경 내용 수신 동의 항목 정리.");
  }

  @Test
  void 개인정보처리방침은_바뀌는_내용을_알린다() {
    assertThat(TermsChangeNoticeService.message(policy("PRIVACY", true)))
        .isEqualTo("2026년 12월 1일부터 개인정보처리방침이 바뀝니다. 바뀌는 내용 수신 동의 항목 정리.");
  }

  private final OpsContentRepository repository = mock(OpsContentRepository.class);
  private final NotificationPublisher publisher = mock(NotificationPublisher.class);
  private final SystemJobRunService jobRunService = mock(SystemJobRunService.class);
  private final TermsChangeNoticeService service =
      new TermsChangeNoticeService(repository, publisher, jobRunService);

  @Test
  void 이용약관_1_2는_전용_시행_안내를_사용한다() {
    service.sendOnce(policy("TERMS", false, "1.2"), EFFECTIVE);
    verifyNoInteractions(repository, publisher, jobRunService);
  }

  @Test
  void 같은_버전과_시행일의_시행_전_안내가_이미_잡혔으면_게시_시점_안내를_보내지_않는다() {
    when(jobRunService.runOnce(any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              if (!"terms-notice-event".equals(invocation.getArgument(0))) {
                invocation.<Runnable>getArgument(4).run();
                return true;
              }
              return false;
            });
    when(jobRunService.statusOf(any())).thenReturn(java.util.Optional.of("RUNNING"));

    service.sendOnce(policy("TERMS", true), EFFECTIVE);

    verify(publisher, never()).publish(any());
  }

  @Test
  void 게시_시점_안내는_문서마다_한_번이고_선점_키에_버전이_들어간다() {
    when(jobRunService.runOnce(any(), any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(4).run();
              return true;
            });
    when(repository.activeUserIds()).thenReturn(java.util.List.of(5L));

    service.sendOnce(policy("TERMS", true), EFFECTIVE);

    verify(jobRunService)
        .runOnce(eq("terms-change-notice"), eq(null), eq("terms-change-notice:1"), any(), any());
    verify(jobRunService)
        .runOnce(
            eq("terms-notice-event"),
            eq(null),
            eq("terms-notice-event:TERMS:2026-12-01:2026-12-01"),
            any(),
            any());
    verify(publisher).publish(any());
  }

  @Test
  void 같은_시행일이어도_버전이_다른_정정판은_다른_사건이다() {
    PolicyRow corrected =
        new PolicyRow(
            2L,
            "TERMS",
            "2026-12-02",
            "PUBLISHED",
            "본문",
            "정정",
            null,
            false,
            EFFECTIVE,
            EFFECTIVE,
            1L,
            2L,
            1L);

    assertThat(TermsNoticeEvent.key("TERMS", corrected.version(), corrected.effectiveAt()))
        .isNotEqualTo(TermsNoticeEvent.key("TERMS", "2026-12-01", EFFECTIVE));
  }
}
