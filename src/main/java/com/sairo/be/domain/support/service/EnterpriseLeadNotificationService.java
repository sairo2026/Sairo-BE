package com.sairo.be.domain.support.service;

import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class EnterpriseLeadNotificationService {
  private static final Logger log =
      LoggerFactory.getLogger(EnterpriseLeadNotificationService.class);

  private final JdbcClient jdbc;
  private final MailSender mailSender;
  private final String recipient;

  public EnterpriseLeadNotificationService(
      JdbcClient jdbc,
      MailSender mailSender,
      @Value("${sairo.support.lead-notify-email:}") String recipient) {
    this.jdbc = jdbc;
    this.mailSender = mailSender;
    this.recipient = recipient.strip();
  }

  void enqueue(long leadId) {
    if (recipient.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            INSERT INTO enterprise_lead_notification (lead_id, recipient)
            VALUES (:leadId, :recipient)
            ON CONFLICT (lead_id) DO NOTHING
            """)
        .param("leadId", leadId)
        .param("recipient", recipient)
        .update();
  }

  public void deliverDue() {
    if (recipient.isEmpty()) {
      return;
    }
    for (Notice notice : claimDue()) {
      try {
        mailSender.send(
            new MailMessage(
                notice.recipient(),
                "[사이로 도입 문의] #" + notice.leadId(),
                "도입 문의가 접수되었습니다. 운영 콘솔에서 접수 번호 " + notice.leadId() + "를 확인해 주세요.",
                "sairo-enterprise-lead/" + notice.leadId()));
        jdbc.sql("UPDATE enterprise_lead_notification SET sent_at = now() WHERE lead_id = :leadId")
            .param("leadId", notice.leadId())
            .update();
      } catch (RuntimeException e) {
        log.warn(
            "도입 문의 알림 발송 확인 실패 leadId={} reason={}", notice.leadId(), e.getClass().getSimpleName());
      }
    }
  }

  private List<Notice> claimDue() {
    return jdbc.sql(
            """
            UPDATE enterprise_lead_notification n
               SET attempt_count = n.attempt_count + 1,
                   retry_at = now() + INTERVAL '15 minutes'
             WHERE n.lead_id IN (
               SELECT lead_id FROM enterprise_lead_notification
                WHERE sent_at IS NULL AND retry_at <= now()
                  AND attempt_count < :attemptLimit AND created_at > now() - INTERVAL '22 hours'
                ORDER BY retry_at, lead_id
                LIMIT 10 FOR UPDATE SKIP LOCKED)
            RETURNING n.lead_id, n.recipient
            """)
        .param("attemptLimit", mailSender.supportsIdempotency() ? 8 : 1)
        .query((rs, row) -> new Notice(rs.getLong("lead_id"), rs.getString("recipient")))
        .list();
  }

  private record Notice(long leadId, String recipient) {}
}
