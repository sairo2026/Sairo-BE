package com.sairo.be.domain.legal.service;

import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import java.sql.Timestamp;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class IncidentAlerts {

  private static final Logger log = LoggerFactory.getLogger(IncidentAlerts.class);

  public record Channel(String logToken, String services, String mailPrefix, String eventCode) {}

  private final JdbcClient jdbc;
  private final MailSender mailSender;
  private final String alertEmail;
  private final Channel channel;

  public IncidentAlerts(
      JdbcClient jdbc, MailSender mailSender, String alertEmail, Channel channel) {
    this.jdbc = jdbc;
    this.mailSender = mailSender;
    this.alertEmail = alertEmail == null ? "" : alertEmail.strip();
    this.channel = channel;
  }

  public void reconcile(String title, boolean active, String summary, Instant now) {
    boolean open =
        jdbc.sql(
                "SELECT EXISTS (SELECT 1 FROM incident_log WHERE title = :title AND status IN"
                    + " ('DETECTED','CONFIRMED','RESPONDING'))")
            .param("title", title)
            .query(Boolean.class)
            .single();
    if (active && !open) {
      jdbc.sql(
              "INSERT INTO incident_log (title, affected_services, status, detected_at, summary)"
                  + " VALUES (:title, :services, 'DETECTED', :now, :summary)")
          .param("title", title)
          .param("services", channel.services())
          .param("now", Timestamp.from(now))
          .param("summary", summary)
          .update();
      log.error("{}_ALERT title={} summary={}", channel.logToken(), title, summary);
      sendMail(title, summary);
    } else if (!active && open) {
      jdbc.sql(
              "UPDATE incident_log SET status = 'RECOVERED', recovered_at = :now, summary ="
                  + " coalesce(summary, '') || ' | 자동 해제: 조건이 사라짐' WHERE title = :title"
                  + " AND status IN ('DETECTED','CONFIRMED','RESPONDING')")
          .param("title", title)
          .param("now", Timestamp.from(now))
          .update();
      log.info("{}_ALERT_RESOLVED title={}", channel.logToken(), title);
    }
  }

  private void sendMail(String title, String summary) {
    if (alertEmail.isEmpty()) {
      return;
    }
    try {
      mailSender.send(
          new MailMessage(alertEmail, channel.mailPrefix() + title, summary)
              .withEventCode(channel.eventCode()));
    } catch (RuntimeException e) {
      log.warn("{}_ALERT_MAIL_FAILED reason={}", channel.logToken(), e.getClass().getSimpleName());
    }
  }
}
