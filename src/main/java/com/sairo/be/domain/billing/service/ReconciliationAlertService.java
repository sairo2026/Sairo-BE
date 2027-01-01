package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.ApprovalsAfterCancellation;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.IncidentCondition;
import com.sairo.be.domain.billing.repository.LateFirstPayments;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.RevokedOffice;
import com.sairo.be.domain.billing.repository.RevokedOfficeSettlements.State;
import com.sairo.be.domain.billing.repository.UnapprovedOfficeCharges;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.support.PaymentSendLock;
import com.sairo.be.global.support.SecurityEventLog;
import com.sairo.be.global.support.TimeRules;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 거래 대사 경보다. 대사 항목·청구서·환불·배치 실행 기록에서 이상 상태를 매번 현재 값으로 다시 계산해 경보를 만든다. 오래된 대사 행을 그대로 믿지 않으므로 이미 PG에서
 * 확정된 확인 중 상태가 영원히 경보로 남지 않는다. 경보는 심각도별 재발송 주기마다 system_job_run 키로 한 번만 보내고, 운영 콘솔 장애
 * 목록(incident_log)에 한 건으로 열었다가 조건이 사라지면 복구로 닫는다. 발송은 오류 로그, 장애 목록, 운영 경보 메일(주소를 설정한 경우) 세 곳이며 새 외부
 * 서비스를 쓰지 않는다.
 */
@Slf4j
@Profile("!migrate")
@Service
public class ReconciliationAlertService {

  static final String JOB_NAME = "billing-reconciliation-alert";
  static final String RECOVERY_JOB_NAME = "billing-reconciliation-recovery";
  static final String MAIL_OUTCOME_UNKNOWN = "ALERT_MAIL_OUTCOME_UNKNOWN";
  static final int RECOVERY_MAIL_ATTEMPTS = 8;
  private static final Duration RECOVERY_MAIL_RETRY_STEP = Duration.ofMinutes(5);
  private static final Duration RECOVERY_MAIL_STUCK_AFTER = Duration.ofMinutes(15);
  private static final Duration RECOVERY_MAIL_WITHIN = Duration.ofDays(7);
  private static final Duration MAIL_KEY_VALID_FOR = Duration.ofHours(23);
  private static final String MAIL_UNCONFIRMED = "ALERT_MAIL_UNCONFIRMED";
  private static final String MAIL_STALE = "STALE_RUNNING";
  private static final String RECOVERY_KEY = "recon-recovery:";
  private static final String WITH_CAUSE = ":with-cause";
  private static final String DELIVERED_KEY = "recon-alert-delivered:";
  private static final Set<String> KEY_ALREADY_USED = Set.of("RESEND_409");
  static final String TITLE_PREFIX = "[대사경보] ";
  static final String LOG_TOKEN = "RECON_ALERT";
  public static final String AFFECTED_SERVICES = "결제·환불 거래 대사";
  public static final String AUTO_RECOVERED = " | 자동 해제: 조건이 사라짐";

  public static final String REVOKED_OFFICE_TITLE =
      TITLE_PREFIX + Type.OFFICE_REVOKED_HANDLING_REQUIRED.name() + ":office:";

  public static final String APPROVED_AFTER_CANCELLATION_TITLE =
      TITLE_PREFIX + Type.PAYMENT_APPROVED_AFTER_CANCELLATION.name() + ":invoice:";

  private static final String STILL_SENDING = "보내는 작업이 아직 끝나지 않음";
  private static final String NOT_HELD_YET = "보류로 넘기지 못함";

  private static final Set<String> KNOWN_TYPES =
      Arrays.stream(Type.values()).map(Type::name).collect(Collectors.toUnmodifiableSet());

  /** 확인 중(결과 불명확) 상태가 이 시간을 넘으면 주의, 아래 시간을 넘으면 높음·긴급으로 올린다. */
  static final Duration UNDETERMINED_WARNING_AFTER = Duration.ofHours(2);

  static final Duration UNDETERMINED_HIGH_AFTER = Duration.ofHours(24);
  static final Duration UNDETERMINED_CRITICAL_AFTER = Duration.ofHours(72);

  /** 해결되지 않은 대사 불일치가 이 시간을 넘으면 장기 미해결로 올린다. */
  static final Duration LONG_UNRESOLVED_AFTER = Duration.ofHours(72);

  /** 전일 대사가 이 시각(KST 자정 뒤)까지 한 번도 시작하지 않으면 누락으로 본다. */
  static final Duration RECONCILIATION_START_DEADLINE = Duration.ofHours(3);

  static final Duration RECONCILIATION_RUNNING_STUCK_AFTER = Duration.ofHours(2);
  static final int REPEATED_FAILURE_COUNT = 2;
  private static final int SUBJECT_MAX = 90;

  public enum Severity {
    /** 돈이 어긋났을 가능성이 크다. 자주 다시 알린다. */
    CRITICAL(Duration.ofHours(4), true),
    HIGH(Duration.ofHours(24), true),
    /** 아직 이르지만 지켜볼 상태다. 로그에만 남긴다. */
    WARNING(Duration.ofHours(72), false);

    private final Duration resendEvery;
    private final boolean notifies;

    Severity(Duration resendEvery, boolean notifies) {
      this.resendEvery = resendEvery;
      this.notifies = notifies;
    }
  }

  public enum Type {
    PG_ONLY_TRANSACTION,
    INTERNAL_ONLY_TRANSACTION,
    AMOUNT_MISMATCH,
    LONG_UNRESOLVED,
    DUPLICATE_SUCCESS,
    REFUND_OVER_LIMIT,
    LEGAL_WITHDRAWAL_PENDING,
    CHARGE_ORDER_ON_HOLD,
    CHARGE_PROCESSING_STALE,
    UNDETERMINED_REFUND,
    UNDETERMINED_ENTRY,
    LAUNCH_PAID_BENEFIT_UNRECORDED,
    LATE_FIRST_PAYMENT_RENEWAL_STOPPED,
    OFFICE_NOT_APPROVED_CHARGE_STOPPED,
    OFFICE_REVOKED_HANDLING_REQUIRED,
    PAYMENT_APPROVED_AFTER_CANCELLATION,
    OFFICE_REVOKED_DECISION_NEEDED,
    JOB_FAILED,
    JOB_REPEATED_FAILURE,
    JOB_MISSING,
    JOB_STUCK
  }

  /** 경보 한 건이다. subject는 같은 문제를 가리키는 안정된 식별자라 중복 경보와 해결 판정의 기준이 된다. */
  public record Alert(
      Type type, Severity severity, String subject, String detail, IncidentCondition condition) {

    public Alert(Type type, Severity severity, String subject, String detail) {
      this(type, severity, subject, detail, IncidentCondition.ALWAYS);
    }

    String key() {
      return type.name() + ":" + subject;
    }
  }

  /** 한 번 점검한 결과다. */
  public record ScanResult(int active, int sent, int opened, int recovered) {}

  private final JdbcClient jdbcClient;
  private final SystemJobRunService jobRunService;
  private final PaymentGatewayRouter paymentGatewayRouter;
  private final HeldChargeOrders heldOrders;
  private final MailSender mailSender;
  private final String alertEmail;
  private final boolean revokedOfficeSettlementEnabled;

  public ReconciliationAlertService(
      JdbcClient jdbcClient,
      SystemJobRunService jobRunService,
      PaymentGatewayRouter paymentGatewayRouter,
      MailSender mailSender,
      String alertEmail) {
    this(jdbcClient, jobRunService, paymentGatewayRouter, mailSender, alertEmail, false);
  }

  @Autowired
  public ReconciliationAlertService(
      JdbcClient jdbcClient,
      SystemJobRunService jobRunService,
      PaymentGatewayRouter paymentGatewayRouter,
      MailSender mailSender,
      @Value("${sairo.ops.alert-email:}") String alertEmail,
      @Value("${sairo.billing.revoked-office-settlement-enabled:false}")
          boolean revokedOfficeSettlementEnabled) {
    this.revokedOfficeSettlementEnabled = revokedOfficeSettlementEnabled;
    this.jdbcClient = jdbcClient;
    this.jobRunService = jobRunService;
    this.paymentGatewayRouter = paymentGatewayRouter;
    this.heldOrders = new HeldChargeOrders(jdbcClient);
    this.mailSender = mailSender;
    this.alertEmail = alertEmail == null ? "" : alertEmail.strip();
  }

  /** 지금 상태로 경보를 계산해 보내고, 조건이 사라진 경보의 장애 건을 복구로 닫는다. */
  public ScanResult scan(Instant now) {
    List<Alert> alerts = detect(now);
    int sent = 0;
    int opened = 0;
    for (Alert alert : alerts) {
      if (!alert.severity().notifies) {
        log.warn(
            "{} severity={} type={} subject={} detail={}",
            LOG_TOKEN,
            alert.severity(),
            alert.type(),
            alert.subject(),
            alert.detail());
        continue;
      }
      Optional<OpenedIncident> incident = openIncident(alert, now);
      if (incident.isEmpty()) {
        continue;
      }
      if (incident.get().created()) {
        opened++;
      }
      if (sendOnce(alert, incident.get(), now)) {
        sent++;
      }
    }
    int recovered = recoverCleared(alerts, now);
    sendRecoveryMails(now);
    return new ScanResult(alerts.size(), sent, opened, recovered);
  }

  private boolean sendOnce(Alert alert, OpenedIncident incident, Instant now) {
    long bucket = now.getEpochSecond() / alert.severity().resendEvery.toSeconds();
    String key =
        "recon-alert:" + alert.key() + ":" + alert.severity() + ":" + incident.id() + ":" + bucket;
    return jobRunService.runOnce(
        JOB_NAME, null, key, now, () -> deliver(alert, incident.id(), key));
  }

  private void deliver(Alert alert, long incidentId, String key) {
    log.error(
        "{} severity={} type={} subject={} detail={}",
        LOG_TOKEN,
        alert.severity(),
        alert.type(),
        alert.subject(),
        alert.detail());
    SecurityEventLog.of(SecurityEventLog.Type.RECONCILIATION_ALERT)
        .severity(alert.severity())
        .alertType(alert.type())
        .log();
    if (alertEmail.isEmpty()) {
      throw new SystemJobSkipped(SystemJobSkipped.NOT_CONFIGURED);
    }
    send(
        "[사이로 대사경보] " + alert.severity() + " " + alert.type(),
        "대상: " + alert.subject() + "\n내용: " + alert.detail() + "\n운영 콘솔 장애 목록에서 확인하세요.",
        key,
        "BILLING_RECONCILIATION_ALERT");
    if (alert.type() == Type.LATE_FIRST_PAYMENT_RENEWAL_STOPPED) {
      recordDelivered(incidentId);
    }
  }

  private void send(String subject, String body, String key, String eventCode) {
    try {
      mailSender.send(
          new MailMessage(alertEmail, subject, body, mailKey(key)).withEventCode(eventCode));
    } catch (MailDeliveryException e) {
      throw new SystemJobFailure(
          KEY_ALREADY_USED.contains(e.code())
                  || (e.outcomeUnknown() && !mailSender.supportsIdempotency())
              ? MAIL_OUTCOME_UNKNOWN
              : e.outcomeUnknown() ? MAIL_UNCONFIRMED : "ALERT_MAIL_FAILED");
    } catch (RuntimeException e) {
      throw new SystemJobFailure("ALERT_MAIL_FAILED");
    }
  }

  private static String mailKey(String key) {
    return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private void recordDelivered(long incidentId) {
    try {
      jdbcClient
          .sql(
              """
              INSERT INTO system_job_run (job_name, idempotency_key, status, finished_at)
              VALUES (:job, :key, 'SUCCESS', now()) ON CONFLICT (idempotency_key) DO NOTHING
              """)
          .param("job", JOB_NAME)
          .param("key", DELIVERED_KEY + incidentId)
          .update();
    } catch (RuntimeException e) {
      log.warn("{}_DELIVERY_UNRECORDED reason={}", LOG_TOKEN, e.getClass().getSimpleName());
    }
  }

  /** 같은 경보의 열린 장애 건이 없을 때만 새로 연다. 열린 건이 있으면 그 건을 돌려준다. */
  private Optional<OpenedIncident> openIncident(Alert alert, Instant now) {
    String title = title(alert);
    IncidentCondition condition = alert.condition();
    Optional<Long> open =
        jdbcClient
            .sql(
                "SELECT id FROM incident_log WHERE title = :title AND status IN"
                    + " ('DETECTED','CONFIRMED','RESPONDING') ORDER BY id DESC LIMIT 1")
            .param("title", title)
            .query(Long.class)
            .optional();
    if (open.isPresent()) {
      if (!holds(condition, title)) {
        return Optional.empty();
      }
      if (alert.type() == Type.CHARGE_PROCESSING_STALE) {
        boolean sending = alert.detail().contains(STILL_SENDING);
        replaceCause(
            open.get(),
            sending ? NOT_HELD_YET : STILL_SENDING,
            sending ? STILL_SENDING : NOT_HELD_YET);
      }
      if (alert.type() == Type.OFFICE_REVOKED_HANDLING_REQUIRED
          && !alert.detail().contains(UnapprovedOfficeCharges.PAYMENT_IN_FLIGHT)) {
        replaceCause(open.get(), UnapprovedOfficeCharges.PAYMENT_IN_FLIGHT, "");
      }
      return Optional.of(new OpenedIncident(open.get(), false));
    }
    return jdbcClient
        .sql(
            """
            INSERT INTO incident_log (title, affected_services, status, detected_at, summary)
            SELECT CAST(:title AS text), CAST(:services AS text), 'DETECTED',
                   CAST(:now AS timestamptz), CAST(:summary AS text)
             WHERE\s\
            """
                + condition.sql()
                + " RETURNING id")
        .params(condition.params())
        .param("title", title)
        .param("services", AFFECTED_SERVICES)
        .param("now", Timestamp.from(now))
        .param("summary", alert.severity() + " " + alert.detail())
        .query(Long.class)
        .optional()
        .map(id -> new OpenedIncident(id, true));
  }

  private boolean holds(IncidentCondition condition, String title) {
    return condition == IncidentCondition.ALWAYS
        || jdbcClient
            .sql("SELECT " + condition.sql())
            .params(condition.params())
            .param("title", title)
            .query(Boolean.class)
            .single();
  }

  private void replaceCause(long incidentId, String before, String after) {
    jdbcClient
        .sql(
            """
            UPDATE incident_log
               SET summary = replace(summary, CAST(:before AS text), CAST(:after AS text))
             WHERE id = :id AND strpos(summary, CAST(:before AS text)) > 0
            """)
        .param("before", before)
        .param("after", after)
        .param("id", incidentId)
        .update();
  }

  private record OpenedIncident(long id, boolean created) {}

  /** 열린 대사경보 장애 건 가운데 이번 점검에서 조건이 사라진 것을 복구로 닫는다. */
  private int recoverCleared(List<Alert> alerts, Instant now) {
    List<String> activeTitles = alerts.stream().map(ReconciliationAlertService::title).toList();
    List<IncidentRow> open =
        jdbcClient
            .sql(
                "SELECT id, title, summary FROM incident_log WHERE title LIKE :prefix AND status IN"
                    + " ('DETECTED','CONFIRMED','RESPONDING')")
            .param("prefix", TITLE_PREFIX + "%")
            .query(
                (rs, n) ->
                    new IncidentRow(
                        rs.getLong("id"), rs.getString("title"), rs.getString("summary")))
            .list();
    Set<String> heldNow =
        heldOrders.all().stream()
            .map(order -> holdTitle(order.invoiceId()))
            .collect(Collectors.toSet());
    Set<String> stoppedNow =
        new LateFirstPayments(jdbcClient)
            .all().stream()
                .map(late -> stoppedRenewalTitle(late.subscriptionId()))
                .collect(Collectors.toSet());
    UnapprovedOfficeCharges unapproved = new UnapprovedOfficeCharges(jdbcClient);
    int recovered = 0;
    for (IncidentRow row : open) {
      if (!KNOWN_TYPES.contains(typeOf(row.title()))
          || activeTitles.contains(row.title())
          || heldNow.contains(row.title())
          || stoppedNow.contains(row.title())) {
        continue;
      }
      int closed;
      try {
        boolean includeCause = stoppedRenewalNeverAnnounced(row);
        String key =
            RECOVERY_KEY + row.id() + ":" + now.toEpochMilli() + (includeCause ? WITH_CAUSE : "");
        closed = unapproved.recover(row.id(), now, RECOVERY_JOB_NAME, key);
      } catch (RuntimeException e) {
        log.warn(
            "{}_RECOVERY_DEFERRED title={} reason={}",
            LOG_TOKEN,
            row.title(),
            e.getClass().getSimpleName());
        continue;
      }
      if (closed == 1) {
        recovered++;
        log.info("{}_RESOLVED title={}", LOG_TOKEN, row.title());
      }
    }
    return recovered;
  }

  private void sendRecoveryMails(Instant now) {
    if (alertEmail.isEmpty()) {
      return;
    }
    try {
      releaseStuckRecoveryMails(now);
      for (RecoveryMail mail : dueRecoveryMails(now)) {
        jobRunService.runOnce(
            RECOVERY_JOB_NAME, null, mail.key(), now, () -> sendRecoveryMail(mail));
      }
    } catch (RuntimeException e) {
      log.warn("{}_RECOVERY_MAIL_FAILED reason={}", LOG_TOKEN, e.getClass().getSimpleName());
    }
  }

  private void releaseStuckRecoveryMails(Instant now) {
    jdbcClient
        .sql(
            """
            UPDATE system_job_run SET status = 'FAILED', finished_at = now(), error_code = :error
             WHERE job_name = :job AND status = 'RUNNING' AND started_at < :before
            """)
        .param("error", mailSender.supportsIdempotency() ? MAIL_STALE : MAIL_OUTCOME_UNKNOWN)
        .param("job", RECOVERY_JOB_NAME)
        .param("before", Timestamp.from(now.minus(RECOVERY_MAIL_STUCK_AFTER)))
        .update();
  }

  private List<RecoveryMail> dueRecoveryMails(Instant now) {
    return jdbcClient
        .sql(
            """
            SELECT j.idempotency_key, i.id, i.title, i.summary
              FROM system_job_run j
              JOIN incident_log i
                ON i.id = CAST(split_part(j.idempotency_key, ':', 2) AS bigint)
             WHERE j.job_name = :job AND j.status = 'FAILED'
               AND j.error_code IS DISTINCT FROM :unknown
               AND (j.error_code NOT IN (:unconfirmed) OR j.started_at > :keyValidSince)
               AND j.attempt_count <= :attempts
               AND j.scheduled_at > :since
               AND j.started_at + (j.attempt_count - 1) * make_interval(secs => :step) <= :now
             ORDER BY j.id
            """)
        .param("job", RECOVERY_JOB_NAME)
        .param("unknown", MAIL_OUTCOME_UNKNOWN)
        .param("unconfirmed", List.of(MAIL_UNCONFIRMED, MAIL_STALE))
        .param("keyValidSince", Timestamp.from(now.minus(MAIL_KEY_VALID_FOR)))
        .param("attempts", RECOVERY_MAIL_ATTEMPTS)
        .param("since", Timestamp.from(now.minus(RECOVERY_MAIL_WITHIN)))
        .param("now", Timestamp.from(now))
        .param("step", RECOVERY_MAIL_RETRY_STEP.toSeconds())
        .query(
            (rs, n) ->
                new RecoveryMail(
                    rs.getString("idempotency_key"),
                    new IncidentRow(
                        rs.getLong("id"), rs.getString("title"), rs.getString("summary"))))
        .list();
  }

  private record RecoveryMail(String key, IncidentRow incident) {}

  private void sendRecoveryMail(RecoveryMail mail) {
    IncidentRow row = mail.incident();
    boolean unannounced = mail.key().endsWith(WITH_CAUSE);
    send(
        "[사이로 대사경보] " + (unannounced ? "발생 후 복구" : "복구"),
        "대상: "
            + row.title().substring(TITLE_PREFIX.length())
            + (unannounced ? unannouncedStoppedRenewal(row) : "")
            + "\n조건이 사라져 장애 건을 자동으로 닫았습니다. 운영 콘솔 장애 목록에서 확인하세요.",
        mail.key(),
        "BILLING_RECONCILIATION_RECOVERY");
  }

  private static String unannouncedStoppedRenewal(IncidentRow row) {
    return "\n첫 결제 승인이 늦게 확인돼 자동 갱신을 멈췄던 건입니다. 발생 안내를 보낸 기록이 없어 까닭을 함께 알립니다."
        + (row.summary() == null ? "" : "\n장애 기록: " + row.summary());
  }

  private boolean stoppedRenewalNeverAnnounced(IncidentRow row) {
    String key = row.title().substring(TITLE_PREFIX.length());
    return key.startsWith(Type.LATE_FIRST_PAYMENT_RENEWAL_STOPPED.name() + ":")
        && jdbcClient
            .sql(
                """
                SELECT NOT EXISTS (SELECT 1 FROM system_job_run WHERE idempotency_key = :delivered)
                """)
            .param("delivered", DELIVERED_KEY + row.id())
            .query(Boolean.class)
            .single();
  }

  private record IncidentRow(long id, String title, String summary) {}

  public static String holdTitle(long invoiceId) {
    return TITLE_PREFIX + Type.CHARGE_ORDER_ON_HOLD.name() + ":invoice:" + invoiceId;
  }

  public static String stoppedRenewalTitle(long subscriptionId) {
    return TITLE_PREFIX
        + Type.LATE_FIRST_PAYMENT_RENEWAL_STOPPED.name()
        + ":subscription:"
        + subscriptionId;
  }

  private static String typeOf(String title) {
    int end = title.indexOf(':', TITLE_PREFIX.length());
    return end < 0 ? "" : title.substring(TITLE_PREFIX.length(), end);
  }

  static String title(Alert alert) {
    return TITLE_PREFIX + alert.key();
  }

  /** 현재 상태에서 경보를 모두 계산한다. 저장하지 않는다. */
  List<Alert> detect(Instant now) {
    List<Alert> alerts = new ArrayList<>();
    entryAlerts(now, alerts);
    duplicateSuccess(alerts);
    refundOverLimit(alerts);
    legalWithdrawalPending(now, alerts);
    List<HeldChargeOrders.Order> held = heldOrders.all();
    chargeOrdersOnHold(held, alerts);
    staleProcessingCharges(now, alerts);
    undeterminedRefunds(now, alerts);
    undeterminedEntries(now, held, alerts);
    launchPaidBenefitUnrecorded(alerts);
    renewalsStoppedByLateFirstPayment(alerts);
    chargesStoppedByUnapprovedOffice(now, alerts);
    revokedOffices(alerts);
    approvalsAfterCancellation(now, alerts);
    revokedOfficeDecisions(now, alerts);
    jobAlerts(now, alerts);
    return alerts;
  }

  /**
   * 카드 승인 뒤 출시 유료 프로모션 혜택 기록이 실패해 결제 반영이 되돌아갔고, 그 청구서가 아직 처리 중·확인 중이며 혜택도 없는 경우다. 결제 결과 확인이 다시 반영해
   * 혜택이 기록되거나 청구서가 확정되면 조건이 사라진다.
   */
  private void launchPaidBenefitUnrecorded(List<Alert> alerts) {
    List<Map<String, Object>> rows =
        jdbcClient
            .sql(
                "SELECT f.invoice_id, count(*) AS n, max(f.failure_code) AS code FROM"
                    + " billing_launch_paid_promotion_benefit_failure f JOIN billing_invoice i ON"
                    + " i.id = f.invoice_id WHERE i.status IN ('PROCESSING','VERIFYING') AND NOT"
                    + " EXISTS (SELECT FROM billing_launch_paid_promotion_benefit b WHERE"
                    + " b.first_invoice_id = f.invoice_id) GROUP BY f.invoice_id ORDER BY"
                    + " f.invoice_id")
            .query()
            .listOfRows();
    for (Map<String, Object> row : rows) {
      alerts.add(
          new Alert(
              Type.LAUNCH_PAID_BENEFIT_UNRECORDED,
              Severity.HIGH,
              "invoice:" + row.get("invoice_id"),
              "승인된 출시 유료 프로모션 첫 할인 결제의 혜택 기록 실패 "
                  + row.get("n")
                  + "종류(원인 예: "
                  + row.get("code")
                  + "). 결제는 확인 중으로 남아 결과 확인이 다시 반영함"));
    }
  }

  /** 주문·환불별 가장 최근 대사 항목이 해결되지 않은 불일치인 경우다. 확인 중 항목은 청구서·환불의 현재 상태로 따로 본다. */
  private void entryAlerts(Instant now, List<Alert> alerts) {
    List<EntryRow> rows =
        jdbcClient
            .sql(
                "SELECT e.* FROM (SELECT id, status, pg_order_id, refund_request_id, invoice_id,"
                    + " business_date, internal_amount, pg_amount, min(created_at) OVER"
                    + " (PARTITION BY pg_order_id, refund_request_id, CASE WHEN pg_order_id IS NULL"
                    + " AND refund_request_id IS NULL THEN invoice_id END) AS unresolved_since"
                    + " FROM billing_reconciliation_entry"
                    + " WHERE status IN ('AMOUNT_MISMATCH','PG_ONLY','INTERNAL_ONLY')"
                    + " AND resolved_at IS NULL) e WHERE e.id = (SELECT max(l.id) FROM"
                    + " billing_reconciliation_entry l WHERE l.pg_order_id IS NOT DISTINCT FROM"
                    + " e.pg_order_id AND l.refund_request_id IS NOT DISTINCT FROM"
                    + " e.refund_request_id AND (e.pg_order_id IS NOT NULL OR e.refund_request_id"
                    + " IS NOT NULL OR l.invoice_id IS NOT DISTINCT FROM e.invoice_id))"
                    + " ORDER BY e.id")
            .query(
                (rs, n) ->
                    new EntryRow(
                        rs.getLong("id"),
                        rs.getString("status"),
                        rs.getString("pg_order_id"),
                        (Long) rs.getObject("refund_request_id"),
                        (Long) rs.getObject("invoice_id"),
                        rs.getDate("business_date").toLocalDate(),
                        (Long) rs.getObject("internal_amount"),
                        (Long) rs.getObject("pg_amount"),
                        rs.getTimestamp("unresolved_since").toInstant()))
            .list();
    for (EntryRow row : rows) {
      String subject = subject(row.orderId(), row.refundId(), row.invoiceId());
      String detail =
          "영업일 "
              + row.businessDate()
              + " 내부 "
              + row.internalAmount()
              + "원 / PG "
              + row.pgAmount()
              + "원 (대사 항목 "
              + row.id()
              + ")";
      alerts.add(
          switch (row.status()) {
            case "PG_ONLY" ->
                new Alert(Type.PG_ONLY_TRANSACTION, Severity.CRITICAL, subject, detail);
            case "INTERNAL_ONLY" ->
                new Alert(Type.INTERNAL_ONLY_TRANSACTION, Severity.HIGH, subject, detail);
            default -> new Alert(Type.AMOUNT_MISMATCH, Severity.HIGH, subject, detail);
          });
      if (Duration.between(row.unresolvedSince(), now).compareTo(LONG_UNRESOLVED_AFTER) >= 0) {
        alerts.add(
            new Alert(
                Type.LONG_UNRESOLVED,
                Severity.CRITICAL,
                subject,
                "해결되지 않은 대사 불일치가 " + LONG_UNRESOLVED_AFTER.toHours() + "시간을 넘음. " + detail));
      }
    }
  }

  private void renewalsStoppedByLateFirstPayment(List<Alert> alerts) {
    for (LateFirstPayments.LatePayment late : new LateFirstPayments(jdbcClient).all()) {
      alerts.add(
          new Alert(
              Type.LATE_FIRST_PAYMENT_RENEWAL_STOPPED,
              Severity.HIGH,
              "subscription:" + late.subscriptionId(),
              late.detail()));
    }
  }

  private void chargesStoppedByUnapprovedOffice(Instant now, List<Alert> alerts) {
    for (UnapprovedOfficeCharges.StoppedCharge stopped :
        new UnapprovedOfficeCharges(jdbcClient).due(now)) {
      alerts.add(
          new Alert(
              Type.OFFICE_NOT_APPROVED_CHARGE_STOPPED,
              Severity.HIGH,
              "subscription:" + stopped.subscriptionId(),
              stopped.detail()));
    }
  }

  private void revokedOffices(List<Alert> alerts) {
    for (UnapprovedOfficeCharges.RevokedOffice revoked :
        new UnapprovedOfficeCharges(jdbcClient).revokedOffices()) {
      alerts.add(
          new Alert(
              Type.OFFICE_REVOKED_HANDLING_REQUIRED,
              Severity.HIGH,
              "office:" + revoked.officeId(),
              revoked.detail(),
              IncidentCondition.notClosedByOperatorSince(revoked.revokedAt())));
    }
  }

  private void approvalsAfterCancellation(Instant now, List<Alert> alerts) {
    for (ApprovalsAfterCancellation.Approval approval :
        new ApprovalsAfterCancellation(jdbcClient).unsettled(now)) {
      alerts.add(
          new Alert(
              Type.PAYMENT_APPROVED_AFTER_CANCELLATION,
              Severity.HIGH,
              "invoice:" + approval.invoiceId(),
              approval.detail(),
              approval.refundStatus() == null
                  ? IncidentCondition.notClosedByOperatorSince(approval.confirmedAt())
                  : IncidentCondition.ALWAYS));
    }
  }

  private void revokedOfficeDecisions(Instant now, List<Alert> alerts) {
    for (RevokedOffice revoked : new RevokedOfficeSettlements(jdbcClient).all()) {
      if (!revokedOfficeSettlementEnabled && revoked.state() != State.SUSPENDED) {
        continue;
      }
      revoked
          .decisionNeeded(now, AuthSuspensionService.REAUTH_WINDOW)
          .ifPresent(
              detail ->
                  alerts.add(
                      new Alert(
                          Type.OFFICE_REVOKED_DECISION_NEEDED,
                          Severity.HIGH,
                          "office:" + revoked.officeId(),
                          detail + ". 사무소 " + revoked.officeId())));
    }
  }

  private void duplicateSuccess(List<Alert> alerts) {
    List<Map<String, Object>> rows =
        jdbcClient
            .sql(
                "SELECT invoice_id, count(*) AS n FROM billing_charge_attempt WHERE result ="
                    + " 'SUCCESS' GROUP BY invoice_id HAVING count(*) > 1 ORDER BY invoice_id")
            .query()
            .listOfRows();
    for (Map<String, Object> row : rows) {
      alerts.add(
          new Alert(
              Type.DUPLICATE_SUCCESS,
              Severity.CRITICAL,
              "invoice:" + row.get("invoice_id"),
              "한 청구서에 성공 결제가 " + row.get("n") + "건 있음. 이중 청구 가능성"));
    }
  }

  private void refundOverLimit(List<Alert> alerts) {
    List<Map<String, Object>> rows =
        jdbcClient
            .sql(
                "SELECT i.id, i.amount, sum(r.refund_amount) AS refunded FROM billing_invoice i"
                    + " JOIN refund_request r ON r.invoice_id = i.id AND r.status = 'COMPLETED'"
                    + " GROUP BY i.id, i.amount HAVING sum(r.refund_amount) > i.amount"
                    + " ORDER BY i.id")
            .query()
            .listOfRows();
    for (Map<String, Object> row : rows) {
      alerts.add(
          new Alert(
              Type.REFUND_OVER_LIMIT,
              Severity.CRITICAL,
              "invoice:" + row.get("id"),
              "완료 환불 합계 " + row.get("refunded") + "원이 결제액 " + row.get("amount") + "원을 넘음"));
    }
  }

  private void chargeOrdersOnHold(List<HeldChargeOrders.Order> held, List<Alert> alerts) {
    Map<Long, List<HeldChargeOrders.Order>> byInvoice =
        held.stream()
            .collect(
                Collectors.groupingBy(
                    HeldChargeOrders.Order::invoiceId, LinkedHashMap::new, Collectors.toList()));
    byInvoice.forEach(
        (invoiceId, orders) ->
            alerts.add(
                new Alert(
                    Type.CHARGE_ORDER_ON_HOLD,
                    Severity.CRITICAL,
                    "invoice:" + invoiceId,
                    "승인 여부가 확정되지 않아 새 결제를 보류함. 주문 조회로 승인이 없거나 전액 취소됐다고 확인되거나 대사 항목을 해소해야 다시 결제할 수 있음. "
                        + orders.stream().map(this::describe).collect(Collectors.joining(", ")))));
  }

  private String describe(HeldChargeOrders.Order order) {
    String entry =
        order.entryId() == null
            ? "대사 항목 없음"
            : "영업일 "
                + order.entryDate()
                + " 대사 항목 "
                + order.entryId()
                + " 이동 /ops/billing/reconciliation?businessDate="
                + order.entryDate();
    return entry
        + " 결제액 "
        + order.amount()
        + "원"
        + (order.anotherSucceeded() ? " " + HeldChargeOrders.REFUND_NOT_RECEIVED : "")
        + (BillingChargeService.isFromCurrentSource(paymentGatewayRouter, order.provenance())
            ? ""
            : " (보낸 상점·자격 증명이 지금과 달라 보낸 상점에서 확인해야 하며 해소할 수 없음)");
  }

  private void legalWithdrawalPending(Instant now, List<Alert> alerts) {
    List<PendingLegalWithdrawal> pending =
        jdbcClient
            .sql(
                """
                SELECT r.id, r.pg_requested_at IS NOT NULL AS pg_started,
                       workflow.refund_id IS NOT NULL AS assigned,
                       current_evidence.refund_due_date, current_evidence.decision
                FROM refund_request r
                LEFT JOIN billing_legal_withdrawal_case workflow ON workflow.refund_id = r.id
                LEFT JOIN LATERAL (
                    SELECT e.refund_due_date, e.decision
                    FROM billing_legal_withdrawal_evidence e WHERE e.refund_id = r.id
                    ORDER BY e.id DESC LIMIT 1
                ) current_evidence ON TRUE
                WHERE r.reason_code = 'LEGAL_WITHDRAWAL' AND r.requested_at <= :now
                    AND r.status NOT IN ('REJECTED', 'COMPLETED')
                ORDER BY r.requested_at, r.id
                """)
            .param("now", Timestamp.from(now))
            .query(
                (row, n) ->
                    new PendingLegalWithdrawal(
                        row.getLong("id"),
                        row.getBoolean("pg_started"),
                        row.getBoolean("assigned"),
                        row.getObject("refund_due_date", LocalDate.class),
                        row.getString("decision")))
            .list();
    for (PendingLegalWithdrawal refund : pending) {
      boolean overdue =
          refund.dueDate() != null && TimeRules.isDateOnlyExpired(refund.dueDate(), now);
      String action;
      if (!refund.assigned()) {
        action = "청약철회 담당자를 배정하고 실제 효력일과 적용 근거를 확인하세요.";
      } else if (refund.decision() == null) {
        action = "실제 철회 효력일, 법 적용 여부, 환급 기한을 확인하세요.";
      } else if ("NOT_APPLICABLE".equals(refund.decision())) {
        action = "별도 결제 담당자가 법 적용 제외 근거를 검토하세요.";
      } else if (refund.pgStarted()) {
        action = "결제사 요청의 처리 결과와 실제 환급 완료 여부를 원장에서 대사하세요.";
      } else {
        action = "결제사 요청 기록을 확인하고 청구 정지 또는 취소 및 환급을 우선 처리하세요.";
      }
      String detail = overdue ? "확인한 법정 환급 기한 경과. " + action : action;
      alerts.add(
          new Alert(
              Type.LEGAL_WITHDRAWAL_PENDING,
              overdue ? Severity.CRITICAL : Severity.HIGH,
              "refund:" + refund.id(),
              detail));
    }
  }

  private record PendingLegalWithdrawal(
      long id, boolean pgStarted, boolean assigned, LocalDate dueDate, String decision) {}

  private void staleProcessingCharges(Instant now, List<Alert> alerts) {
    List<StaleCharge> stale =
        jdbcClient
            .sql(
                """
                SELECT i.id, a.id AS attempt_id, a.attempted_at,
                       hashtextextended(CAST(:lock AS text) || i.id, 0) IN (\
                """
                    + PaymentSendLock.SHARED_LOCKS
                    + """
                           ) AS sending
                      FROM billing_invoice i
                      JOIN LATERAL (SELECT id, attempted_at FROM billing_charge_attempt
                                     WHERE invoice_id = i.id
                                     ORDER BY attempt_no DESC LIMIT 1) a ON TRUE
                     WHERE i.status = 'PROCESSING' AND a.attempted_at <= :threshold
                     ORDER BY i.id
                    """)
            .param("lock", PaymentSendLock.BILLING_INVOICE)
            .param(
                "threshold", Timestamp.from(now.minus(BillingChargeService.STALE_PROCESSING_AFTER)))
            .query(
                (rs, n) ->
                    new StaleCharge(
                        rs.getLong("id"),
                        rs.getLong("attempt_id"),
                        rs.getTimestamp("attempted_at").toInstant(),
                        rs.getBoolean("sending")))
            .list();
    for (StaleCharge charge : stale) {
      alerts.add(
          new Alert(
              Type.CHARGE_PROCESSING_STALE,
              Severity.HIGH,
              "invoice:" + charge.invoiceId(),
              "결제가 처리 중으로 "
                  + Duration.between(charge.attemptedAt(), now).toMinutes()
                  + "분 지남. "
                  + (charge.sending() ? STILL_SENDING : NOT_HELD_YET)
                  + ". 결제대행사에서 확인하기 전에 다시 결제하거나 닫지 말아야 함",
              IncidentCondition.stillProcessing(
                  charge.invoiceId(), charge.attemptId(), charge.sending())));
    }
  }

  private record StaleCharge(
      long invoiceId, long attemptId, Instant attemptedAt, boolean sending) {}

  private void undeterminedRefunds(Instant now, List<Alert> alerts) {
    List<Map<String, Object>> rows =
        jdbcClient
            .sql(
                "SELECT id, pg_requested_at FROM refund_request WHERE status IN"
                    + " ('PROCESSING','VERIFYING') AND pg_requested_at IS NOT NULL ORDER BY id")
            .query()
            .listOfRows();
    for (Map<String, Object> row : rows) {
      undetermined(
              Type.UNDETERMINED_REFUND,
              "refund:" + row.get("id"),
              ((Timestamp) row.get("pg_requested_at")).toInstant(),
              now)
          .ifPresent(alerts::add);
    }
  }

  /** 가장 최근 대사 항목이 확인 중으로 남은 채 오래된 경우다. 재조회로도 확정하지 못한 항목이다. */
  private void undeterminedEntries(
      Instant now, List<HeldChargeOrders.Order> held, List<Alert> alerts) {
    Set<String> heldOrderIds =
        held.stream().map(HeldChargeOrders.Order::orderId).collect(Collectors.toSet());
    List<Map<String, Object>> rows =
        jdbcClient
            .sql(
                "SELECT e.id, e.pg_order_id, e.refund_request_id, e.invoice_id, e.created_at FROM"
                    + " billing_reconciliation_entry e WHERE e.status = 'VERIFYING' AND"
                    + " e.resolved_at IS NULL AND e.id = (SELECT max(l.id) FROM"
                    + " billing_reconciliation_entry l WHERE l.pg_order_id IS NOT DISTINCT FROM"
                    + " e.pg_order_id AND l.refund_request_id IS NOT DISTINCT FROM"
                    + " e.refund_request_id AND (e.pg_order_id IS NOT NULL OR e.refund_request_id"
                    + " IS NOT NULL OR l.invoice_id IS NOT DISTINCT FROM e.invoice_id))"
                    + " ORDER BY e.id")
            .query()
            .listOfRows();
    for (Map<String, Object> row : rows) {
      Long refundId = (Long) row.get("refund_request_id");
      if (refundId == null && heldOrderIds.contains((String) row.get("pg_order_id"))) {
        continue;
      }
      undetermined(
              Type.UNDETERMINED_ENTRY,
              subject((String) row.get("pg_order_id"), refundId, (Long) row.get("invoice_id")),
              ((Timestamp) row.get("created_at")).toInstant(),
              now)
          .ifPresent(alerts::add);
    }
  }

  private static Optional<Alert> undetermined(
      Type type, String subject, Instant since, Instant now) {
    Duration age = Duration.between(since, now);
    if (age.compareTo(UNDETERMINED_WARNING_AFTER) < 0) {
      return Optional.empty();
    }
    Severity severity =
        age.compareTo(UNDETERMINED_CRITICAL_AFTER) >= 0
            ? Severity.CRITICAL
            : age.compareTo(UNDETERMINED_HIGH_AFTER) >= 0 ? Severity.HIGH : Severity.WARNING;
    return Optional.of(
        new Alert(type, severity, subject, "PG 결과를 확정하지 못한 채 " + age.toHours() + "시간 지남"));
  }

  /** 대사 배치의 실패·반복 실패·누락·멈춤이다. 전일 대사가 아직 시작할 시간이 되지 않았으면 누락으로 보지 않는다. */
  private void jobAlerts(Instant now, List<Alert> alerts) {
    List<Map<String, Object>> failed =
        jdbcClient
            .sql(
                "SELECT idempotency_key, attempt_count, error_code FROM system_job_run WHERE"
                    + " job_name = :job AND status = 'FAILED' ORDER BY started_at")
            .param("job", BillingReconciliationService.JOB_NAME)
            .query()
            .listOfRows();
    Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
    for (Map<String, Object> row : failed) {
      byKey.put((String) row.get("idempotency_key"), row);
    }
    for (Map<String, Object> row : byKey.values()) {
      alerts.add(
          new Alert(
              Type.JOB_FAILED,
              Severity.HIGH,
              (String) row.get("idempotency_key"),
              "대사 배치 실패. 시도 " + row.get("attempt_count") + "회, 오류 " + row.get("error_code")));
    }
    if (byKey.size() >= REPEATED_FAILURE_COUNT) {
      alerts.add(
          new Alert(
              Type.JOB_REPEATED_FAILURE,
              Severity.CRITICAL,
              "billing-reconciliation",
              "대사 배치가 " + byKey.size() + "개 영업일에서 아직 실패 상태"));
    }
    List<Map<String, Object>> running =
        jdbcClient
            .sql(
                "SELECT idempotency_key FROM system_job_run WHERE job_name = :job AND status ="
                    + " 'RUNNING' AND started_at < :before")
            .param("job", BillingReconciliationService.JOB_NAME)
            .param("before", Timestamp.from(now.minus(RECONCILIATION_RUNNING_STUCK_AFTER)))
            .query()
            .listOfRows();
    for (Map<String, Object> row : running) {
      alerts.add(
          new Alert(
              Type.JOB_STUCK,
              Severity.HIGH,
              (String) row.get("idempotency_key"),
              "대사 배치가 " + RECONCILIATION_RUNNING_STUCK_AFTER.toHours() + "시간 넘게 실행 중"));
    }
    LocalDate previousDay = TimeRules.displayDate(now).minusDays(1);
    for (LocalDate day :
        BillingReconciliationService.missingDays(jdbcClient, null, previousDay.minusDays(1))) {
      alerts.add(
          new Alert(
              Type.JOB_MISSING,
              Severity.HIGH,
              BillingReconciliationService.JOB_NAME + ":" + day,
              "지난 영업일 대사 배치가 시작되지 않음: " + day));
    }
    Instant deadline =
        TimeRules.startOfDisplayDay(previousDay.plusDays(1)).plus(RECONCILIATION_START_DEADLINE);
    if (!now.isBefore(deadline)) {
      String key = BillingReconciliationService.JOB_NAME + ":" + previousDay;
      Long exists =
          jdbcClient
              .sql("SELECT count(*) FROM system_job_run WHERE idempotency_key = :key")
              .param("key", key)
              .query(Long.class)
              .single();
      if (exists == null || exists == 0) {
        alerts.add(
            new Alert(Type.JOB_MISSING, Severity.HIGH, key, "전일 대사 배치가 시작되지 않음. 스케줄러 중단 가능성"));
      }
    }
  }

  private static String subject(String orderId, Long refundId, Long invoiceId) {
    String base =
        refundId != null
            ? "refund:" + refundId
            : orderId == null && invoiceId != null ? "invoice:" + invoiceId : "order:" + orderId;
    return base.length() > SUBJECT_MAX ? base.substring(0, SUBJECT_MAX) : base;
  }

  private record EntryRow(
      long id,
      String status,
      String orderId,
      Long refundId,
      Long invoiceId,
      LocalDate businessDate,
      Long internalAmount,
      Long pgAmount,
      Instant unresolvedSince) {}
}
