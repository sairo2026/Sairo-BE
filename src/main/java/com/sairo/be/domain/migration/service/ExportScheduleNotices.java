package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository.Row;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.support.TimeRules;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ExportScheduleNotices {

  private static final String TYPE = "EXPORT_SCHEDULE";
  private static final String PLACE = "데이터 관리의 '내보내기' 화면에서 ";
  private static final DateTimeFormatter UNTIL = DateTimeFormatter.ofPattern("M월 d일 HH시 mm분");

  private final NotificationPublisher publisher;

  public ExportScheduleNotices(NotificationPublisher publisher) {
    this.publisher = publisher;
  }

  public void ready(Row job) {
    send(
        job.officeId(),
        subject(job.tableCodes())
            + " 정기 내보내기 파일이 준비됐습니다. "
            + PLACE
            + UNTIL.format(TimeRules.toDisplay(job.fileExpiresAt()))
            + "까지 받을 수 있습니다.");
  }

  public void failed(Row job) {
    send(
        job.officeId(),
        subject(job.tableCodes()) + " 정기 내보내기 파일을 만들지 못했습니다. " + PLACE + "다시 만들 수 있습니다.");
  }

  public void stopped(long officeId, String reason) {
    switch (reason) {
      case "OWNER_CHANGED" ->
          send(officeId, "예약한 대표의 권한이 바뀌어 정기 내보내기를 멈췄습니다. 계속 받으려면 " + PLACE + "다시 예약해 주세요.");
      case "OFFICE_RESTRICTED" ->
          send(officeId, "사무소 이용이 제한되어 정기 내보내기를 멈췄습니다. 제한이 풀린 뒤 " + PLACE + "다시 예약해 주세요.");
      default -> {}
    }
  }

  private void send(long officeId, String message) {
    publisher.publishToOwners(officeId, new Notice(officeId, null, TYPE, message, "NONE", null));
  }

  private static String subject(List<String> codes) {
    String first = ExportTables.valueOf(codes.getFirst()).label();
    return codes.size() == 1 ? first : first + " 외 " + (codes.size() - 1) + "개 표의";
  }
}
