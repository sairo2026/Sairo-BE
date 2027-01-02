package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.home.entity.NotificationDeliveryCodes;
import com.sairo.be.domain.home.entity.NotificationType;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository.DueRow;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository.SubscriptionState;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class NotificationDeliveryServiceTest {

  private static final Instant NOW = Instant.parse("2026-11-14T00:00:00Z");

  private final NotificationDeliveryRepository repository =
      mock(NotificationDeliveryRepository.class);
  private final MailSender mailSender = mock(MailSender.class);
  private final NotificationDeliveryService service =
      new NotificationDeliveryService(repository, mailSender, Clock.fixed(NOW, ZoneOffset.UTC));

  {
    when(repository.markSending(any(), any(), any())).thenReturn(true);
    when(repository.markTerminal(any(), any(), anyInt(), any(), any())).thenReturn(true);
  }

  private static DueRow row(int attempts) {
    return new DueRow(
        7L,
        70L,
        "EMAIL",
        attempts,
        3L,
        null,
        "TERMS_CHANGED",
        "약관이 바뀝니다.\n자세한 내용",
        null,
        null,
        null);
  }

  private static DueRow composedRow(String eventCode) {
    return new DueRow(
        8L, 80L, "EMAIL", 0, 3L, 5L, "PAYMENT", "앱 안 문구", eventCode, "[사이로] 결제가 완료되었습니다", "메일 본문");
  }

  @Test
  void 실패_뒤_간격은_5분_30분_2시간이고_그_뒤에는_없다() {
    assertThat(NotificationDeliveryService.delayAfterFailure(1)).contains(Duration.ofMinutes(5));
    assertThat(NotificationDeliveryService.delayAfterFailure(2)).contains(Duration.ofMinutes(30));
    assertThat(NotificationDeliveryService.delayAfterFailure(3)).contains(Duration.ofHours(2));
    assertThat(NotificationDeliveryService.delayAfterFailure(4)).isEmpty();
  }

  @Test
  void 이메일로_전달하는_알림_종류마다_전용_제목이_있다() {
    for (NotificationType type : NotificationType.values()) {
      if (type.deliversByEmail()) {
        assertThat(NotificationDeliveryService.subjectOf(type.name()))
            .startsWith("[사이로] ")
            .isNotEqualTo(NotificationDeliveryService.DEFAULT_SUBJECT);
      }
    }
  }

  @Test
  void 종류별_제목은_정해진_문구다() {
    assertThat(NotificationDeliveryService.subjectOf("OFFICE_REVIEW")).isEqualTo("[사이로] 사무소 인증 안내");
    assertThat(NotificationDeliveryService.subjectOf("MEMBERSHIP_APPROVAL_NEEDED"))
        .isEqualTo("[사이로] 사무소 참여 승인 요청이 도착했습니다");
    assertThat(NotificationDeliveryService.subjectOf("TRIAL_ENDING"))
        .isEqualTo("[사이로] 무료 이용 종료 안내");
    assertThat(NotificationDeliveryService.subjectOf("PLAN_CHANGED")).isEqualTo("[사이로] 구독 변경 안내");
    assertThat(NotificationDeliveryService.subjectOf("PAYMENT")).isEqualTo("[사이로] 결제·환불 안내");
    assertThat(NotificationDeliveryService.subjectOf("RETURN_SCHEDULED"))
        .isEqualTo("[사이로] 데이터 반환 예정 안내");
    assertThat(NotificationDeliveryService.subjectOf("DELETION_SCHEDULED"))
        .isEqualTo("[사이로] 삭제 예정 안내");
    assertThat(NotificationDeliveryService.subjectOf("TERMS_CHANGED")).isEqualTo("[사이로] 약관 변경 안내");
    assertThat(NotificationDeliveryService.subjectOf("MEMBERSHIP_RESULT"))
        .isEqualTo("[사이로] 사무소 참여 결과 안내");
    assertThat(NotificationDeliveryService.subjectOf("OWNER_TRANSFER")).isEqualTo("[사이로] 대표 이전 안내");
  }

  @Test
  void 알_수_없는_종류와_이메일_대상이_아닌_종류는_서비스_안내_제목을_쓴다() {
    assertThat(NotificationDeliveryService.subjectOf("UNKNOWN_TYPE")).isEqualTo("[사이로] 서비스 안내");
    assertThat(NotificationDeliveryService.subjectOf("NOTICE")).isEqualTo("[사이로] 서비스 안내");
    assertThat(NotificationDeliveryService.subjectOf(null)).isEqualTo("[사이로] 서비스 안내");
  }

  @Test
  void 메일_제목은_본문을_자르지_않고_종류_제목을_쓰며_본문은_그대로_보낸다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    ArgumentCaptor<MailSender.MailMessage> captor =
        ArgumentCaptor.forClass(MailSender.MailMessage.class);
    verify(mailSender).send(captor.capture());
    assertThat(captor.getValue().subject()).isEqualTo("[사이로] 약관 변경 안내");
    assertThat(captor.getValue().body())
        .isEqualTo("약관이 바뀝니다.\n자세한 내용" + NotificationDeliveryService.FOOTER);
  }

  @Test
  void 전송에_성공하면_전달_완료로_표시한다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    assertThat(service.deliverDue()).isEqualTo(1);

    verify(mailSender).send(any());
    verify(repository).markDelivered(7L, 1, NOW);
  }

  @Test
  void 첫_실패는_5분_뒤_재시도로_잡는다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new IllegalStateException("보내지 못했다")).when(mailSender).send(any());

    service.deliverDue();

    verify(repository)
        .markRetry(7L, 1, NOW, NOW.plus(Duration.ofMinutes(5)), "IllegalStateException");
    verify(repository, never()).recordAbandoned(any(), any(), any());
  }

  @Test
  void 세_번의_재시도가_모두_실패하면_전달_포기와_시스템_작업_실패를_남긴다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(3)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new IllegalStateException("보내지 못했다")).when(mailSender).send(any());

    service.deliverDue();

    verify(repository).markTerminal(7L, "ABANDONED", 4, NOW, "IllegalStateException");
    verify(repository).recordAbandoned(7L, NOW, "DELIVERY_ABANDONED");
  }

  @Test
  void 받는_주소가_없으면_재시도하지_않고_실패로_끝낸다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.empty());

    service.deliverDue();

    verify(mailSender, never()).send(any());
    verify(repository).markTerminal(eq(7L), eq("FAILED"), eq(1), eq(NOW), eq("NO_RECIPIENT_EMAIL"));
  }

  @Test
  void 저장된_제목과_본문이_있으면_그대로_보내고_행마다_같은_멱등_키를_쓴다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(composedRow("PAYMENT_SUCCEEDED_FIRST")));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    when(repository.subscriptionState(5L)).thenReturn(Optional.empty());

    service.deliverDue();

    ArgumentCaptor<MailSender.MailMessage> captor =
        ArgumentCaptor.forClass(MailSender.MailMessage.class);
    verify(mailSender).send(captor.capture());
    assertThat(captor.getValue().subject()).isEqualTo("[사이로] 결제가 완료되었습니다");
    assertThat(captor.getValue().body()).isEqualTo("메일 본문");
    assertThat(captor.getValue().idempotencyKey()).isEqualTo("sairo-notification-delivery/8");
  }

  @Test
  void 보내는_시점에_상태가_바뀐_앞날_안내는_보내지_않고_대체됨으로_끝낸다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(composedRow("PAYMENT_UPCOMING")));
    when(repository.subscriptionState(5L))
        .thenReturn(Optional.of(new SubscriptionState("ACTIVE", true)));

    service.deliverDue();

    verify(mailSender, never()).send(any());
    verify(repository).markTerminal(8L, "FAILED", 0, NOW, "SUPERSEDED");
  }

  @Test
  void 영구_거절은_재시도하지_않고_바로_실패로_끝낸다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(true, true, "MessageRejectedException"))
        .when(mailSender)
        .send(any());

    service.deliverDue();

    verify(repository).markTerminal(7L, "FAILED", 1, NOW, "MessageRejectedException");
    verify(repository).recordAbandoned(7L, NOW, "DELIVERY_REJECTED");
    verify(repository, never()).markRetry(any(), anyInt(), any(), any(), any());
  }

  @Test
  void 일시_거절은_코드를_남기고_재시도로_잡는다() {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0)));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, true, "SES_429")).when(mailSender).send(any());

    service.deliverDue();

    verify(repository).markRetry(7L, 1, NOW, NOW.plus(Duration.ofMinutes(5)), "SES_429");
  }

  @Test
  void 행_임대는_스케줄러_잠금_최대_유지_시간보다_길다() throws Exception {
    var lock =
        NotificationDeliveryScheduler.class
            .getMethod("run")
            .getAnnotation(net.javacrumbs.shedlock.spring.annotation.SchedulerLock.class);

    assertThat(NotificationDeliveryRepository.CLAIM_LEASE)
        .isGreaterThan(Duration.parse(lock.lockAtMostFor()));
  }

  @Test
  void 한_행의_기록이_실패해도_나머지_행은_계속_처리한다() {
    DueRow second =
        new DueRow(9L, 90L, "EMAIL", 0, 4L, null, "TERMS_CHANGED", "둘째", null, null, null);
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row(0), second));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("a@example.com"));
    when(repository.recipientEmail(4L)).thenReturn(Optional.of("b@example.com"));
    doThrow(new IllegalStateException("db down")).when(repository).markDelivered(7L, 1, NOW);

    service.deliverDue();

    verify(repository).markDelivered(9L, 1, NOW);
  }

  private static DueRow sendingRow(String previousErrorCode) {
    return new DueRow(
        7L,
        70L,
        "EMAIL",
        1,
        3L,
        null,
        "TERMS_CHANGED",
        "약관이 바뀝니다.",
        null,
        null,
        null,
        previousErrorCode);
  }

  private void claim(DueRow row) {
    when(repository.claimDue(NOW, NotificationDeliveryService.BATCH_LIMIT))
        .thenReturn(List.of(row));
  }

  @Test
  void 인증되지_않은_이메일만_있으면_보내지_않고_인증_안_됨_사유를_남긴다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.empty());
    when(repository.emailBlockReason(3L)).thenReturn("EMAIL_NOT_VERIFIED");

    service.deliverDue();

    verify(mailSender, never()).send(any());
    verify(repository).markTerminal(7L, "FAILED", 1, NOW, "EMAIL_NOT_VERIFIED");
    verify(repository, never()).markRetry(any(), anyInt(), any(), any(), any());
    verify(repository, never()).recordAbandoned(any(), any(), any());
  }

  @Test
  void 사무소_수신_자격을_잃은_수신자에게는_보내지_않고_자격_없음_사유를_남긴다() {
    DueRow billing = composedRow("PAYMENT_SUCCEEDED_FIRST");
    claim(billing);
    when(repository.subscriptionState(5L)).thenReturn(Optional.empty());
    when(repository.recipientLostAuthority(3L, 5L, true)).thenReturn(true);
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    verify(mailSender, never()).send(any());
    verify(repository).markTerminal(8L, "FAILED", 1, NOW, "RECIPIENT_NOT_AUTHORIZED");
    verify(repository, never()).recordAbandoned(any(), any(), any());
  }

  @Test
  void 대표_이전_알림은_대표가_아닌_구성원도_받을_수_있어_대표_한정_검사를_하지_않는다() {
    DueRow transfer =
        new DueRow(9L, 90L, "EMAIL", 0, 3L, 5L, "OWNER_TRANSFER", "대표 이전", null, null, null);
    claim(transfer);
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    verify(repository).recipientLostAuthority(3L, 5L, false);
    verify(mailSender).send(any());
  }

  @Test
  void 사건이_달라져_보내지_않은_행과_수신자_없음은_운영_실패_기록을_만들지_않는다() {
    claim(composedRow("PAYMENT_UPCOMING"));
    when(repository.subscriptionState(5L))
        .thenReturn(Optional.of(new SubscriptionState("ACTIVE", true)));

    service.deliverDue();

    verify(repository, never()).recordAbandoned(any(), any(), any());
  }

  @Test
  void 공급자_응답을_받지_못했고_멱등을_지원하지_않으면_다시_보내지_않고_확인_불가로_끝낸다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, false, "SdkClientException"))
        .when(mailSender)
        .send(any());

    service.deliverDue();

    verify(repository).markTerminal(7L, "ABANDONED", 1, NOW, "OUTCOME_UNKNOWN");
    verify(repository).recordAbandoned(7L, NOW, "DELIVERY_OUTCOME_UNKNOWN");
    verify(repository, never()).markRetry(any(), anyInt(), any(), any(), any());
  }

  @Test
  void 공급자_응답을_받지_못해도_멱등을_지원하면_같은_키로_다시_시도한다() {
    claim(row(0));
    when(mailSender.supportsIdempotency()).thenReturn(true);
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, false, "RESEND_IO")).when(mailSender).send(any());

    service.deliverDue();

    verify(repository).markRetry(7L, 1, NOW, NOW.plus(Duration.ofMinutes(5)), "RESEND_IO");
    verify(repository, never()).recordAbandoned(any(), any(), any());
  }

  @Test
  void 공급자가_일시_오류로_응답했으면_멱등을_지원하지_않아도_다시_시도한다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, true, "SES_503")).when(mailSender).send(any());

    service.deliverDue();

    verify(repository).markRetry(7L, 1, NOW, NOW.plus(Duration.ofMinutes(5)), "SES_503");
  }

  @Test
  void 보내기_직전에_시도_표식을_남긴다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    var order = org.mockito.Mockito.inOrder(repository, mailSender);
    order
        .verify(repository)
        .markSending(7L, NOW.plus(NotificationDeliveryRepository.CLAIM_LEASE), NOW);
    order.verify(mailSender).send(any());
    order.verify(repository).markDelivered(7L, 1, NOW);
  }

  @Test
  void 이전_전송이_끝났는지_알_수_없는_행은_멱등을_지원하지_않으면_다시_보내지_않는다() {
    claim(sendingRow("SEND_IN_PROGRESS"));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    verify(mailSender, never()).send(any());
    verify(repository).markTerminal(7L, "ABANDONED", 2, NOW, "OUTCOME_UNKNOWN");
    verify(repository).recordAbandoned(7L, NOW, "DELIVERY_OUTCOME_UNKNOWN");
  }

  @Test
  void 이전_전송이_끝났는지_알_수_없는_행도_멱등을_지원하면_같은_키로_다시_보낸다() {
    claim(sendingRow("SEND_IN_PROGRESS"));
    when(mailSender.supportsIdempotency()).thenReturn(true);
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    verify(mailSender).send(any());
    verify(repository).markDelivered(7L, 2, NOW);
  }

  @Test
  void 이전_시도가_오류로_끝난_행은_정상_재시도로_보낸다() {
    claim(sendingRow("SES_503"));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));

    service.deliverDue();

    verify(mailSender).send(any());
  }

  @Test
  void 전달_행의_큰_분류는_공급자_접수와_정책상_미발송과_확인_불가와_실패를_구분한다() {
    assertThat(NotificationDeliveryCodes.kindOf("PENDING", null))
        .isEqualTo(NotificationDeliveryCodes.Kind.PENDING);
    assertThat(NotificationDeliveryCodes.kindOf("DELIVERED", null))
        .isEqualTo(NotificationDeliveryCodes.Kind.ACCEPTED_BY_PROVIDER);
    for (String code :
        List.of(
            "SUPERSEDED", "NO_RECIPIENT_EMAIL", "EMAIL_NOT_VERIFIED", "RECIPIENT_NOT_AUTHORIZED")) {
      assertThat(NotificationDeliveryCodes.kindOf("FAILED", code))
          .as(code)
          .isEqualTo(NotificationDeliveryCodes.Kind.NOT_SENT_BY_POLICY);
    }
    assertThat(NotificationDeliveryCodes.kindOf("ABANDONED", "OUTCOME_UNKNOWN"))
        .isEqualTo(NotificationDeliveryCodes.Kind.OUTCOME_UNKNOWN);
    assertThat(NotificationDeliveryCodes.kindOf("FAILED", "MessageRejectedException"))
        .isEqualTo(NotificationDeliveryCodes.Kind.FAILED);
    assertThat(NotificationDeliveryCodes.kindOf("ABANDONED", "SES_503"))
        .isEqualTo(NotificationDeliveryCodes.Kind.FAILED);
  }

  @Test
  void 임대를_잃은_행은_보내지_않고_건너뛴다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    when(repository.markSending(7L, NOW.plus(NotificationDeliveryRepository.CLAIM_LEASE), NOW))
        .thenReturn(false);

    service.deliverDue();

    verify(mailSender, never()).send(any());
    verify(repository, never()).markDelivered(any(), anyInt(), any());
    verify(repository, never()).markRetry(any(), anyInt(), any(), any(), any());
    verify(repository, never()).markTerminal(any(), any(), anyInt(), any(), any());
  }

  @Test
  void 요청이_서버로_가지_않은_실패는_멱등을_지원하지_않아도_재시도한다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, false, true, "UnknownHostException"))
        .when(mailSender)
        .send(any());

    service.deliverDue();

    verify(repository)
        .markRetry(7L, 1, NOW, NOW.plus(Duration.ofMinutes(5)), "UnknownHostException");
    verify(repository, never()).recordAbandoned(any(), any(), any());
  }

  @Test
  void 요청이_간_뒤_응답이_없으면_확인_불가로_종결한다() {
    claim(row(0));
    when(repository.recipientEmail(3L)).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, false, false, "SdkClientException"))
        .when(mailSender)
        .send(any());

    service.deliverDue();

    verify(repository).markTerminal(7L, "ABANDONED", 1, NOW, "OUTCOME_UNKNOWN");
  }

  @Test
  void 짧은_네트워크_단절_한_번에_배치_전체가_종결되지_않는다() {
    DueRow second =
        new DueRow(9L, 90L, "EMAIL", 0, 4L, null, "TERMS_CHANGED", "둘째", null, null, null);
    when(repository.claimDue(any(), anyInt())).thenReturn(List.of(row(0), second));
    when(repository.recipientEmail(any())).thenReturn(Optional.of("user@example.com"));
    doThrow(new MailDeliveryException(false, false, true, "ConnectException"))
        .doNothing()
        .when(mailSender)
        .send(any());

    service.deliverDue();

    verify(repository, never()).markTerminal(any(), eq("ABANDONED"), anyInt(), any(), any());
    verify(repository).markRetry(7L, 1, NOW, NOW.plus(Duration.ofMinutes(5)), "ConnectException");
    verify(repository).markDelivered(9L, 1, NOW);
  }
}
