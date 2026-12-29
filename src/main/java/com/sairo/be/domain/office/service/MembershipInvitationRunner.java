package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.service.MembershipInvitationProcessor.Prepared;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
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

  public void run(long invitationId) {
    try {
      processor.prepare(invitationId).ifPresent(this::deliver);
    } catch (RuntimeException e) {
      log.warn(
          "직원 초대 처리 실패 invitationId={} failureType={}", invitationId, e.getClass().getSimpleName());
      postponeQuietly(invitationId);
    }
  }

  public void runDue() {
    processor.due().forEach(this::run);
  }

  private void deliver(Prepared prepared) {
    try {
      mailSender.send(prepared.mail());
    } catch (MailDeliveryException e) {
      log.warn(
          "직원 초대 메일 발송 실패 invitationId={} permanent={} code={}",
          prepared.invitationId(),
          e.isPermanent(),
          e.code());
      if (!e.isPermanent()) {
        return;
      }
    }
    processor.delivered(prepared);
  }

  private void postponeQuietly(long invitationId) {
    try {
      processor.postpone(invitationId);
    } catch (RuntimeException e) {
      log.warn(
          "직원 초대 재시도 예약 실패 invitationId={} failureType={}",
          invitationId,
          e.getClass().getSimpleName());
    }
  }
}
