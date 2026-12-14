package com.sairo.be.domain.support.service;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.support.HmacSupport;
import java.time.OffsetDateTime;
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
            ON CONFLICT DO NOTHING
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
                    subject(notice.leadId()),
                    body(notice.leadId()),
                    notice.idempotencyKey())
                .withEventCode("ENTERPRISE_LEAD_RECEIVED"));
        jdbc.sql("UPDATE enterprise_lead_notification SET sent_at = now() WHERE lead_id = :leadId")
            .param("leadId", notice.leadId())
            .update();
      } catch (MailDeliveryException e) {
        log.warn(
            "도입 문의 알림 발송 거절 leadId={} permanent={} code={}",
            notice.leadId(),
            e.isPermanent(),
            e.code());
        settleAfterRejection(notice.leadId(), e);
      } catch (RuntimeException e) {
        log.warn(
            "도입 문의 알림 발송 확인 실패 leadId={} reason={}", notice.leadId(), e.getClass().getSimpleName());
      }
    }
  }

  static String subject(long leadId) {
    return "[사이로] 신규 도입 문의가 접수되었습니다 (접수 번호 " + leadId + ")";
  }

  static String body(long leadId) {
    return "새 도입 문의가 접수되었습니다. 접수 번호 " + leadId + ", 운영 화면에서 확인하세요.";
  }

  private void settleAfterRejection(long leadId, MailDeliveryException e) {
    if (e.isPermanent()) {
      jdbc.sql("UPDATE enterprise_lead_notification SET attempt_count = 8 WHERE lead_id = :leadId")
          .param("leadId", leadId)
          .update();
    } else if (!e.outcomeUnknown()) {
      jdbc.sql(
              "UPDATE enterprise_lead_notification SET attempt_count = GREATEST(attempt_count - 1,"
                  + " 0) WHERE lead_id = :leadId")
          .param("leadId", leadId)
          .update();
    }
  }

  private List<Notice> claimDue() {
    return jdbc.sql(
            """
            UPDATE enterprise_lead_notification n
               SET attempt_count = n.attempt_count + 1,
                   retry_at = now() + INTERVAL '15 minutes'
              FROM (
                SELECT q.lead_id, l.tracking_key_hash
                  FROM enterprise_lead_notification q
                  JOIN enterprise_lead l ON l.id = q.lead_id
                 WHERE q.sent_at IS NULL AND q.retry_at <= now()
                   AND q.attempt_count < :attemptLimit
                   AND q.created_at > now() - INTERVAL '22 hours'
                 ORDER BY q.retry_at, q.lead_id
                 LIMIT 10 FOR UPDATE OF q SKIP LOCKED
              ) due
             WHERE n.lead_id = due.lead_id
            RETURNING n.lead_id, n.recipient, n.created_at, due.tracking_key_hash
            """)
        .param("attemptLimit", mailSender.supportsIdempotency() ? 8 : 1)
        .query(
            (rs, row) -> {
              long leadId = rs.getLong("lead_id");
              var createdAt = rs.getObject("created_at", OffsetDateTime.class).toInstant();
              String identity = leadId + "/" + createdAt + "/" + rs.getString("tracking_key_hash");
              String key = "sairo-enterprise-lead/v1/" + HmacSupport.sha256Hex(identity);
              return new Notice(leadId, rs.getString("recipient"), key);
            })
        .list();
  }

  private record Notice(long leadId, String recipient, String idempotencyKey) {}
}
