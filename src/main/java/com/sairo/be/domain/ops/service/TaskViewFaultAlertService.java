package com.sairo.be.domain.ops.service;

import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Slf4j
@Profile("!migrate")
@Service
public class TaskViewFaultAlertService {

  static final String TITLE = "[업무 목록] 보기 구분 저장 실패";
  private static final String OPEN = " AND status IN ('DETECTED','CONFIRMED','RESPONDING')";

  private final JdbcClient jdbc;
  private final MailSender mailSender;
  private final Clock clock;
  private final String alertEmail;

  public TaskViewFaultAlertService(
      JdbcClient jdbc,
      MailSender mailSender,
      Clock clock,
      @Value("${sairo.ops.alert-email:}") String alertEmail) {
    this.jdbc = jdbc;
    this.mailSender = mailSender;
    this.clock = clock;
    this.alertEmail = alertEmail == null ? "" : alertEmail.strip();
  }

  public void check() {
    Optional<String> fault =
        jdbc.sql(
                "SELECT concat('위치 ', f.place, ', 오류 코드 ', f.error_code) FROM task_view_fault f"
                    + " WHERE EXISTS (SELECT FROM task_view_control WHERE state IN ('FILLING',"
                    + " 'READY')) ORDER BY f.failed_at LIMIT 1")
            .query(String.class)
            .optional();
    Timestamp now = Timestamp.from(clock.instant());
    if (fault.isEmpty()) {
      jdbc.sql(
              "UPDATE incident_log SET status = 'RECOVERED', recovered_at = :now, summary ="
                  + " coalesce(summary, '') || ' | 자동 해제: 조건이 사라짐' WHERE title = :title"
                  + OPEN)
          .param("title", TITLE)
          .param("now", now)
          .update();
      return;
    }
    String summary = "업무 저장은 정상이고 업무 목록은 이전 조회 방식으로 돌아갔다. 보기 구분을 끄고 다시 켜야 복구된다. " + fault.get();
    int opened =
        jdbc.sql(
                "INSERT INTO incident_log (title, affected_services, status, detected_at, summary)"
                    + " SELECT :title, '업무 목록', 'DETECTED', :now, :summary WHERE NOT EXISTS"
                    + " (SELECT FROM incident_log WHERE title = :title"
                    + OPEN
                    + ")")
            .param("title", TITLE)
            .param("now", now)
            .param("summary", summary)
            .update();
    if (opened == 1) {
      log.error("TASK_VIEW_FAULT_ALERT summary={}", summary);
      sendMail(summary);
    }
  }

  private void sendMail(String summary) {
    if (alertEmail.isEmpty()) {
      return;
    }
    try {
      mailSender.send(
          new MailMessage(alertEmail, "[사이로] " + TITLE, summary).withEventCode("TASK_VIEW_FAULT"));
    } catch (RuntimeException e) {
      log.warn("TASK_VIEW_FAULT_ALERT_MAIL_FAILED reason={}", e.getClass().getSimpleName());
    }
  }
}
