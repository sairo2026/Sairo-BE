package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.legal.service.IncidentAlerts;
import com.sairo.be.domain.legal.service.IncidentAlerts.Channel;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class OpsDeletionRecordService {

  static final String MISSING_TITLE = "[파기기록] 결과 기록 누락";
  static final Duration MISSING_GRACE = Duration.ofHours(1);
  private static final String LOG_TOKEN = "DELETION_RECORD";
  private static final int BATCH_LIMIT = 100;

  private final OpsDeletionQueueRepository repository;
  private final OpsDeletionQueueService queue;
  private final TransactionTemplate transaction;
  private final IncidentAlerts alerts;
  private final Clock clock;

  public OpsDeletionRecordService(
      OpsDeletionQueueRepository repository,
      OpsDeletionQueueService queue,
      TransactionTemplate transaction,
      JdbcClient jdbc,
      MailSender mailSender,
      Clock clock,
      @Value("${sairo.ops.alert-email:}") String alertEmail) {
    this.repository = repository;
    this.queue = queue;
    this.transaction = transaction;
    this.alerts =
        new IncidentAlerts(
            jdbc,
            mailSender,
            alertEmail,
            new Channel(LOG_TOKEN, "개인정보 파기 기록", "[사이로 파기기록] ", "DELETION_RECORD_ALERT"));
    this.clock = clock;
  }

  public int completeMissing() {
    int completed = 0;
    for (long queueId : repository.unrecordedPurgeIds(BATCH_LIMIT)) {
      try {
        if (Boolean.TRUE.equals(transaction.execute(status -> queue.completeRecord(queueId)))) {
          completed++;
          log.warn("{}_COMPLETED queueId={}", LOG_TOKEN, queueId);
        }
      } catch (RuntimeException e) {
        log.error(
            "{}_FAILED queueId={} reason={} sqlState={}",
            LOG_TOKEN,
            queueId,
            e.getClass().getSimpleName(),
            LogMasking.sqlState(e));
      }
    }
    Instant now = clock.instant();
    transaction.executeWithoutResult(
        status -> {
          long missing = repository.countUnrecordedPurges(now.minus(MISSING_GRACE));
          alerts.reconcile(
              MISSING_TITLE,
              missing > 0,
              "파기는 끝났지만 실행 결과가 기록되지 않은 건 " + missing + "건. 운영 콘솔 파기 목록과 감사 기록을 대조한다.",
              now);
        });
    return completed;
  }
}
