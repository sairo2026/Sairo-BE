package com.sairo.be.domain.contract.repository;

import com.sairo.be.global.config.ContractFollowupSettings;
import com.sairo.be.global.support.ContractDues;
import com.sairo.be.global.support.ContractDues.Action;
import com.sairo.be.global.support.ContractDues.Due;
import com.sairo.be.global.support.ContractDues.Step;
import com.sairo.be.global.support.ContractDues.Work;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ContractScheduleRepository {

  public record Installment(
      String installmentType,
      int sequenceNo,
      LocalDate scheduledDate,
      long scheduledAmount,
      long paidAmount) {

    public boolean paid() {
      return paidAmount >= scheduledAmount;
    }
  }

  public record WorkTarget(Long contractId, boolean due) {}

  public record WorkTask(String sourceType, Long taskId, String status) {}

  public record NoticeTarget(
      Long contractId,
      Long officeId,
      String propertyName,
      Long managingMembershipId,
      String kind,
      int sequenceNo,
      LocalDate dueDate,
      Instant scheduleCreatedAt) {}

  private final JdbcClient jdbcClient;
  private final ContractFollowupSettings settings;

  public ContractScheduleRepository(JdbcClient jdbcClient, ContractFollowupSettings settings) {
    this.jdbcClient = jdbcClient;
    this.settings = settings;
  }

  public List<Installment> installments(Long contractId) {
    return jdbcClient
        .sql(
            "SELECT s.installment_type, s.sequence_no, s.scheduled_date, s.scheduled_amount, "
                + ContractDues.PAID
                + " AS paid_amount FROM contract_payment_schedule s WHERE s.contract_id = :contract"
                + " ORDER BY s.installment_type, s.sequence_no")
        .param("contract", contractId)
        .query(
            (rs, i) ->
                new Installment(
                    rs.getString("installment_type"),
                    rs.getInt("sequence_no"),
                    rs.getObject("scheduled_date", LocalDate.class),
                    rs.getLong("scheduled_amount"),
                    rs.getLong("paid_amount")))
        .list();
  }

  public List<WorkTask> workTasks(Long officeId, Long contractId) {
    return jdbcClient
        .sql(
            "SELECT source_type, id, status FROM task WHERE office_id = :office AND source_id ="
                + " :contract AND source_type IN ('CONTRACT_INTERIM','CONTRACT_BALANCE',"
                + "'CONTRACT_MOVE_IN','CONTRACT_MATURITY')")
        .param("office", officeId)
        .param("contract", contractId)
        .query(
            (rs, i) ->
                new WorkTask(rs.getString("source_type"), rs.getLong("id"), rs.getString("status")))
        .list();
  }

  public Optional<Long> pageEnd(long after, int size) {
    return jdbcClient
        .sql(
            "SELECT max(p.id) FROM (SELECT c.id FROM contract c WHERE c.id > :after ORDER BY c.id"
                + " LIMIT :size) p HAVING max(p.id) IS NOT NULL")
        .param("after", after)
        .param("size", size)
        .query(Long.class)
        .optional();
  }

  public Optional<Long> officeOf(Long contractId) {
    return jdbcClient
        .sql("SELECT office_id FROM contract WHERE id = :contract")
        .param("contract", contractId)
        .query(Long.class)
        .optional();
  }

  public List<WorkTarget> workTargets(long after, long last, LocalDate today) {
    return jdbcClient
        .sql(
            "SELECT c.id, "
                + taskColumns("b", "balance", "BALANCE")
                + taskColumns("i", "interim", "INTERIM")
                + taskColumns("m", "move_in", null)
                + "settlement.outdated AS settlement_outdated, "
                + ContractDues.COLUMNS
                + " FROM contract c"
                + ContractDues.LATERAL
                + task("b", "CONTRACT_BALANCE")
                + task("i", "CONTRACT_INTERIM")
                + task("m", "CONTRACT_MOVE_IN")
                + " WHERE c.id > :after AND c.id <= :last AND ("
                + ContractDues.ACTIVE
                + " OR EXISTS (SELECT 1 FROM task o WHERE o.source_id = c.id AND o.source_type IN"
                + " ('CONTRACT_INTERIM','CONTRACT_MOVE_IN') AND o.office_id = c.office_id AND"
                + " o.status = 'TODO')) ORDER BY c.id")
        .param("after", after)
        .param("last", last)
        .param("from", settings.from())
        .param("today", today)
        .query(
            (rs, i) -> {
              Due due = ContractDues.due(rs);
              List<Step> changed = new ArrayList<>();
              collect(rs, "balance", due.balance(), changed);
              collect(rs, "interim", due.interim(), changed);
              collect(rs, "move_in", due.moveIn(), changed);
              boolean outdated = rs.getBoolean("settlement_outdated");
              WorkTarget target =
                  new WorkTarget(
                      rs.getLong("id"),
                      outdated
                          || changed.stream()
                              .anyMatch(
                                  step -> step.date() == null || !step.date().isAfter(today)));
              return Optional.of(target).filter(row -> outdated || !changed.isEmpty());
            })
        .list()
        .stream()
        .flatMap(Optional::stream)
        .toList();
  }

  private void collect(ResultSet rs, String kind, Step step, List<Step> changed)
      throws SQLException {
    if (step.next(work(rs, kind), null, settings.from()) != Action.KEEP) {
      changed.add(step);
    }
  }

  private static Work work(ResultSet rs, String kind) throws SQLException {
    String status = rs.getString(kind + "_task");
    return status == null
        ? null
        : new Work(
            status,
            rs.getObject(kind + "_task_date", LocalDate.class),
            ContractDues.instant(rs, kind + "_task_completed_at"),
            rs.getBoolean(kind + "_task_automatic"),
            rs.getObject(kind + "_task_sequence", Integer.class));
  }

  private static String taskColumns(String alias, String kind, String installmentType) {
    String sequence =
        installmentType == null
            ? "CAST(NULL AS integer)"
            : "CASE WHEN "
                + alias
                + ".status = 'DONE' AND step."
                + kind
                + "_state = 'OPEN' THEN "
                + ContractDues.sequenceAt(installmentType, alias + ".completed_at")
                + " END";
    return "%1$s.status AS %2$s_task, %1$s.due_date AS %2$s_task_date, %1$s.completed_at AS"
        .concat(" %2$s_task_completed_at, COALESCE(%1$s.completed_at = %1$s.auto_completed_at,")
        .concat(" false) AS %2$s_task_automatic, %3$s AS %2$s_task_sequence, ")
        .formatted(alias, kind, sequence);
  }

  private static String task(String alias, String sourceType) {
    return " LEFT JOIN task "
        + alias
        + " ON "
        + alias
        + ".source_id = c.id AND "
        + alias
        + ".source_type = '"
        + sourceType
        + "' AND "
        + alias
        + ".office_id = c.office_id";
  }

  public boolean tryLockContract(Long contractId) {
    return jdbcClient
        .sql("SELECT id FROM contract WHERE id = :contract FOR UPDATE SKIP LOCKED")
        .param("contract", contractId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  public boolean scanMissed(String name, String key, Instant startOfDay, int maxAttempts) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql(
                "SELECT COALESCE((SELECT r.status = 'FAILED' AND r.attempt_count < :attempts FROM"
                    + " system_job_run r WHERE r.idempotency_key = :key), NOT EXISTS (SELECT 1"
                    + " FROM shedlock l WHERE l.name = :name AND l.locked_at >= timezone('utc',"
                    + " CAST(:since AS timestamptz))))")
            .param("attempts", maxAttempts)
            .param("key", key)
            .param("name", name)
            .param("since", Timestamp.from(startOfDay))
            .query(Boolean.class)
            .single());
  }

  public List<Long> officesWithFailedJobs(
      String jobName, Collection<String> errorCodes, Instant since) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT office_id FROM system_job_run WHERE job_name = :job AND status ="
                + " 'FAILED' AND error_code IN (:codes) AND started_at >= :since ORDER BY"
                + " office_id")
        .param("job", jobName)
        .param("codes", errorCodes)
        .param("since", Timestamp.from(since))
        .query(Long.class)
        .list();
  }

  public List<NoticeTarget> noticeTargets(
      long after, long last, LocalDate today, boolean officeTimings, int defaultLeadDays) {
    return noticeTargets(
        "c.id > :after AND c.id <= :last",
        Map.of("after", after, "last", last),
        today,
        officeTimings,
        defaultLeadDays);
  }

  public List<NoticeTarget> noticeTargetsDueOn(
      Long officeId, LocalDate today, boolean officeTimings, int defaultLeadDays) {
    return noticeTargets(
        "c.office_id = :office AND d.due_date = CAST(:today AS date)",
        Map.of("office", officeId),
        today,
        officeTimings,
        defaultLeadDays);
  }

  private List<NoticeTarget> noticeTargets(
      String scope,
      Map<String, ?> params,
      LocalDate today,
      boolean officeTimings,
      int defaultLeadDays) {
    return jdbcClient
        .sql(
            "SELECT c.id AS contract_id, c.office_id, p.name AS property_name,"
                + " c.managing_membership_id, d.kind, d.sequence_no, d.due_date,"
                + " d.schedule_created_at FROM contract c JOIN property p ON p.id ="
                + " c.property_id"
                + ContractDues.LATERAL
                + " CROSS JOIN LATERAL (VALUES ('INTERIM', step.interim_state,"
                + " step.interim_sequence, step.interim_date, pay.interim_created_at),"
                + " ('BALANCE', step.balance_state, 0, step.balance_date,"
                + " pay.balance_created_at), ('MOVE_IN', step.move_in_state, 0,"
                + " step.move_in_date, CAST(NULL AS timestamptz))) AS d (kind, state,"
                + " sequence_no, due_date, schedule_created_at) LEFT JOIN contract_notice_timing n"
                + " ON CAST(:timings AS boolean) AND n.office_id = c.office_id AND n.notice_kind"
                + " = d.kind WHERE "
                + scope
                + " AND"
                + ContractDues.ACTIVE
                + " AND d.state = 'OPEN' AND d.due_date >= CAST(:today AS date)"
                + " AND d.due_date <= CAST(:today AS date) + CASE WHEN n.lead_days IS NULL THEN"
                + " CAST(:lead AS integer) ELSE (SELECT max(l.days) FROM unnest(n.lead_days) AS"
                + " l(days)) END ORDER BY c.id, d.kind")
        .params(params)
        .param("from", settings.from())
        .param("today", today)
        .param("timings", officeTimings)
        .param("lead", defaultLeadDays)
        .query(
            (rs, i) ->
                new NoticeTarget(
                    rs.getLong("contract_id"),
                    rs.getLong("office_id"),
                    rs.getString("property_name"),
                    rs.getLong("managing_membership_id"),
                    rs.getString("kind"),
                    rs.getInt("sequence_no"),
                    rs.getObject("due_date", LocalDate.class),
                    ContractDues.instant(rs, "schedule_created_at")))
        .list();
  }
}
