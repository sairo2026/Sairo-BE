package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.repository.MembershipInvitationRepository.Ref;
import com.sairo.be.domain.office.service.MembershipInvitationProcessor.Prepared;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Slf4j
@Profile("!migrate")
@Service
public class MembershipInvitationRunner {

  private final MembershipInvitationProcessor processor;
  private final MailSender mailSender;

  public MembershipInvitationRunner(
      MembershipInvitationProcessor processor, MailSender mailSender) {
    this.processor = processor;
    this.mailSender = mailSender;
  }

  public void run(Ref ref) {
    try {
      processor.prepare(ref).ifPresent(this::deliver);
    } catch (RuntimeException e) {
      log.warn(
          "직원 초대 처리 실패 invitationId={} failureType={}", ref.id(), e.getClass().getSimpleName());
      postponeQuietly(ref);
    }
  }

  public void runDue() {
    processor.due().forEach(this::run);
    List<Ref> abandoned = processor.abandonExhausted();
    if (!abandoned.isEmpty()) {
      log.error("직원 초대를 끝내 처리하지 못함 count={}", abandoned.size());
    }
  }

  private void deliver(Prepared prepared) {
    long invitationId = prepared.ref().id();
    try {
      mailSender.send(prepared.mail());
    } catch (MailDeliveryException e) {
      log.warn(
          "직원 초대 메일 발송 실패 invitationId={} permanent={} outcomeUnknown={} code={}",
          invitationId,
          e.isPermanent(),
          e.outcomeUnknown(),
          e.code());
      boolean mayDuplicate = e.outcomeUnknown() && !mailSender.supportsIdempotency();
      if (!e.isPermanent() && !mayDuplicate) {
        return;
      }
    } catch (RuntimeException e) {
      log.warn(
          "직원 초대 메일 발송 실패 invitationId={} failureType={}",
          invitationId,
          e.getClass().getSimpleName());
      return;
    }
    processor.delivered(prepared.ref());
  }

  private void postponeQuietly(Ref ref) {
    try {
      processor.postpone(ref);
    } catch (RuntimeException e) {
      log.warn(
          "직원 초대 재시도 예약 실패 invitationId={} failureType={}", ref.id(), e.getClass().getSimpleName());
    }
  }
}
