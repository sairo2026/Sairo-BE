package com.sairo.be.domain.office.service;

import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeRegistrationNotices {

  private static final DateTimeFormatter DUE_FORMAT =
      DateTimeFormatter.ofPattern("yyyy년 M월 d일 HH:mm", Locale.KOREAN);

  private final NotificationPublisher publisher;

  public OfficeRegistrationNotices(NotificationPublisher publisher) {
    this.publisher = publisher;
  }

  public void approved(long applicantUserId, long officeId, long registrationId) {
    publish(
        applicantUserId,
        officeId,
        registrationId,
        "사무소 등록 신청이 승인되었습니다. 로그인한 뒤 다음 단계를 확인해 주세요.",
        "OFFICE_REGISTRATION_APPROVED",
        "[사이로] 사무소 등록이 승인되었습니다");
  }

  public void supplementRequested(long applicantUserId, long registrationId, Instant dueAt) {
    publish(
        applicantUserId,
        null,
        registrationId,
        "사무소 등록 신청에 보완이 필요합니다. "
            + TimeRules.toDisplayOffset(dueAt).format(DUE_FORMAT)
            + "까지 심사 상태 화면에서 보완할 내용을 확인하고 다시 제출해 주세요.",
        "OFFICE_REGISTRATION_SUPPLEMENT_REQUESTED",
        "[사이로] 사무소 등록 신청에 보완이 필요합니다");
  }

  public void rejected(long applicantUserId, long registrationId) {
    publish(
        applicantUserId,
        null,
        registrationId,
        "사무소 등록 신청이 반려되었습니다. 심사 상태 화면에서 사유를 확인해 주세요.",
        "OFFICE_REGISTRATION_REJECTED",
        "[사이로] 사무소 등록 신청이 반려되었습니다");
  }

  private void publish(
      long applicantUserId,
      Long officeId,
      long registrationId,
      String message,
      String eventCode,
      String emailSubject) {
    publisher.publishWithoutFailingCaller(
        new Notice(
            officeId,
            applicantUserId,
            "OFFICE_REVIEW",
            message,
            "OFFICE_REGISTRATION",
            registrationId,
            eventCode,
            emailSubject,
            null));
  }
}
