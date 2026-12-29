package com.sairo.be.domain.home.service;

import com.sairo.be.domain.home.entity.NotificationDeliveryCodes;
import com.sairo.be.domain.home.entity.NotificationType;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository.DueRow;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.NotificationPublisher;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/**
 * 알림의 이메일 전달을 맡는다. 전달 대기 행을 잡아 한 건씩 보내고 일시 실패는 5분, 30분, 2시간 뒤에 다시 시도하며 재시도해도 소용없는 거절은 바로 실패로 끝낸다. 세
 * 번의 재시도가 모두 실패하면 전달 포기로 두고 시스템 작업 실패 행을 남긴다. 전달 완료는 공급자가 발송 요청을 받아들였다는 뜻이며 수신 확인이 아니다. 인증된 로그인
 * 이메일이 없거나 수신 자격을 잃었으면 보내지 않고 사유 코드로 남긴다. 공급자 응답을 받지 못했고 멱등 키를 지원하지 않으면 같은 메일이 두 번 나갈 수 있어 다시 보내지
 * 않고 확인 불가로 끝낸다.
 */
@Profile("!migrate")
@Service
public class NotificationDeliveryService {

  static final String EMAIL = "EMAIL";
  static final int BATCH_LIMIT = 100;
  static final List<Duration> RETRY_DELAYS =
      List.of(Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2));
  static final String IDEMPOTENCY_PREFIX = "sairo-notification-delivery/";
  static final String SUBJECT_PREFIX = "[사이로] ";
  static final String DEFAULT_SUBJECT = SUBJECT_PREFIX + "서비스 안내";
  static final Map<NotificationType, String> SUBJECTS = subjects();
  static final String FOOTER = NotificationPublisher.EMAIL_FOOTER;

  private static final Logger log = LoggerFactory.getLogger(NotificationDeliveryService.class);

  private final NotificationDeliveryRepository repository;
  private final MailSender mailSender;
  private final Clock clock;

  public NotificationDeliveryService(
      NotificationDeliveryRepository repository, MailSender mailSender, Clock clock) {
    this.repository = repository;
    this.mailSender = mailSender;
    this.clock = clock;
  }

  /** 실패 뒤 시도 횟수에 따른 다음 시도까지의 간격이다. 재시도를 모두 썼으면 빈 값이다. */
  static Optional<Duration> delayAfterFailure(int attemptCountAfterFailure) {
    int index = attemptCountAfterFailure - 1;
    return index >= 0 && index < RETRY_DELAYS.size()
        ? Optional.of(RETRY_DELAYS.get(index))
        : Optional.empty();
  }

  private static Map<NotificationType, String> subjects() {
    Map<NotificationType, String> subjects = new EnumMap<>(NotificationType.class);
    subjects.put(NotificationType.OFFICE_REVIEW, "사무소 인증 안내");
    subjects.put(NotificationType.MEMBERSHIP_APPROVAL_NEEDED, "사무소 참여 승인 요청이 도착했습니다");
    subjects.put(NotificationType.TRIAL_ENDING, "무료 이용 종료 안내");
    subjects.put(NotificationType.PLAN_CHANGED, "구독 변경 안내");
    subjects.put(NotificationType.PAYMENT, "결제·환불 안내");
    subjects.put(NotificationType.RETURN_SCHEDULED, "데이터 반환 예정 안내");
    subjects.put(NotificationType.DELETION_SCHEDULED, "삭제 예정 안내");
    subjects.put(NotificationType.TERMS_CHANGED, "약관 변경 안내");
    subjects.put(NotificationType.OWNER_TRANSFER, "대표 이전 안내");
    subjects.put(NotificationType.MEMBERSHIP_RESULT, "사무소 참여 결과 안내");
    subjects.replaceAll((type, title) -> SUBJECT_PREFIX + title);
    return subjects;
  }

  static String subjectOf(String type) {
    try {
      return SUBJECTS.getOrDefault(NotificationType.valueOf(type), DEFAULT_SUBJECT);
    } catch (IllegalArgumentException | NullPointerException e) {
      return DEFAULT_SUBJECT;
    }
  }

  public int deliverDue() {
    Instant now = clock.instant();
    List<DueRow> due = repository.claimDue(now, BATCH_LIMIT);
    for (DueRow row : due) {
      try {
        deliver(row, now);
      } catch (RuntimeException e) {
        log.error("알림 이메일 전달 기록 실패 deliveryId={} 유형={}", row.id(), e.getClass().getSimpleName());
      }
    }
    return due.size();
  }

  private void deliver(DueRow row, Instant now) {
    int attempt = row.attemptCount() + 1;
    if (row.officeId() != null
        && row.eventCode() != null
        && NotificationEmailFreshness.isStale(
            row.eventCode(), repository.subscriptionState(row.officeId()))) {
      repository.markTerminal(
          row.id(), "FAILED", row.attemptCount(), now, NotificationDeliveryCodes.SUPERSEDED);
      return;
    }
    if (repository.recipientLostAuthority(
        row.recipientUserId(), row.officeId(), ownerOnly(row.type()))) {
      repository.markTerminal(
          row.id(), "FAILED", attempt, now, NotificationDeliveryCodes.RECIPIENT_NOT_AUTHORIZED);
      return;
    }
    Optional<String> email = repository.recipientEmail(row.recipientUserId());
    if (email.isEmpty() || email.get().isBlank()) {
      String reason = repository.emailBlockReason(row.recipientUserId());
      repository.markTerminal(
          row.id(),
          "FAILED",
          attempt,
          now,
          reason == null ? NotificationDeliveryCodes.NO_RECIPIENT_EMAIL : reason);
      return;
    }
    if (NotificationDeliveryCodes.SEND_IN_PROGRESS.equals(row.previousErrorCode())
        && !mailSender.supportsIdempotency()) {
      markOutcomeUnknown(row, attempt, now);
      return;
    }
    if (!repository.markSending(
        row.id(), now.plus(NotificationDeliveryRepository.CLAIM_LEASE), now)) {
      log.warn("알림 이메일 임대를 잃어 발송을 건너뜀 deliveryId={}", row.id());
      return;
    }
    try {
      mailSender.send(
          new MailMessage(
              email.get(),
              row.emailSubject() != null ? row.emailSubject() : subjectOf(row.type()),
              row.emailBody() != null ? row.emailBody() : row.message() + FOOTER,
              IDEMPOTENCY_PREFIX + row.id(),
              null,
              row.eventCode() == null ? row.type() : row.eventCode(),
              row.id()));
    } catch (RuntimeException e) {
      recordFailure(row, attempt, now, e);
      return;
    }
    repository.markDelivered(row.id(), attempt, now);
  }

  private static boolean ownerOnly(String type) {
    return !NotificationType.OWNER_TRANSFER.name().equals(type)
        && !NotificationType.MEMBERSHIP_RESULT.name().equals(type);
  }

  private void markOutcomeUnknown(DueRow row, int attempt, Instant now) {
    log.warn("알림 이메일 발송 결과 확인 불가 deliveryId={} attempt={}", row.id(), attempt);
    if (repository.markTerminal(
        row.id(), "ABANDONED", attempt, now, NotificationDeliveryCodes.OUTCOME_UNKNOWN)) {
      repository.recordAbandoned(row.id(), now, "DELIVERY_OUTCOME_UNKNOWN");
    }
  }

  private void recordFailure(DueRow row, int attempt, Instant now, RuntimeException e) {
    log.warn("알림 이메일 전달 실패 deliveryId={} attempt={}", row.id(), attempt);
    String code = errorCode(e);
    if (e instanceof MailDeliveryException delivery) {
      if (delivery.isPermanent()) {
        if (repository.markTerminal(row.id(), "FAILED", attempt, now, code)) {
          repository.recordAbandoned(row.id(), now, "DELIVERY_REJECTED");
        }
        return;
      }
      if (delivery.outcomeUnknown() && !mailSender.supportsIdempotency()) {
        markOutcomeUnknown(row, attempt, now);
        return;
      }
    }
    Optional<Duration> delay = delayAfterFailure(attempt);
    if (delay.isPresent()) {
      repository.markRetry(row.id(), attempt, now, now.plus(delay.get()), code);
    } else if (repository.markTerminal(row.id(), "ABANDONED", attempt, now, code)) {
      repository.recordAbandoned(row.id(), now, "DELIVERY_ABANDONED");
    }
  }

  private static String errorCode(RuntimeException e) {
    String name =
        e instanceof MailDeliveryException delivery
            ? delivery.code()
            : e.getClass().getSimpleName();
    return name.length() <= 80 ? name : name.substring(0, 80);
  }
}
