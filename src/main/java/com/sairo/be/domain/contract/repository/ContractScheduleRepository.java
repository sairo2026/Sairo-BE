package com.sairo.be.domain.contract.repository;

import com.sairo.be.global.config.ContractFollowupSettings;
import com.sairo.be.global.support.ContractDues;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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

  private static final String ACTIVE =
      " c.contract_status = 'SIGNED' AND c.duplicate_excluded_at IS NULL";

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

  public List<Long> workTargets(long after, long last, LocalDate today, boolean dueOnly) {
    return jdbcClient
        .sql(
            "SELECT c.id FROM contract c"
                + ContractDues.LATERAL
                + task("b", "CONTRACT_BALANCE")
                + task("i", "CONTRACT_INTERIM")
                + task("m", "CONTRACT_MOVE_IN")
                + " WHERE c.id > :after AND c.id <= :last AND"
                + ACTIVE
                + " AND ((b.id IS NULL AND due.balance_open AND due.balance_date >= :from)"
                + " OR (b.status = 'TODO' AND (NOT due.balance_open OR b.due_date <>"
                + " due.balance_date))"
                + " OR (i.id IS NULL AND pay.interim_date >= :from)"
                + " OR (i.status = 'TODO' AND (due.interim_settled OR i.due_date <>"
                + " pay.interim_date))"
                + " OR (m.id IS NULL AND due.move_in_date IS NOT NULL AND due.move_in_expected)"
                + " OR (m.status = 'TODO' AND m.due_date <> due.move_in_date))"
                + " AND (NOT CAST(:dueOnly AS boolean) OR LEAST(due.balance_date,"
                + " pay.interim_date, due.move_in_date) <= CAST(:today AS date)) ORDER BY c.id")
        .param("after", after)
        .param("last", last)
        .param("from", settings.from())
        .param("today", today)
        .param("dueOnly", dueOnly)
        .query(Long.class)
        .list();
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

  public boolean lockContract(Long contractId) {
    return jdbcClient
        .sql("SELECT id FROM contract WHERE id = :contract FOR UPDATE")
        .param("contract", contractId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  public List<NoticeTarget> noticeTargets(
      long after, long last, LocalDate today, boolean officeTimings, int defaultLeadDays) {
    return jdbcClient
        .sql(
            "SELECT c.id AS contract_id, c.office_id, p.name AS property_name,"
                + " c.managing_membership_id, d.kind, d.sequence_no, d.due_date,"
                + " d.schedule_created_at FROM contract c JOIN property p ON p.id ="
                + " c.property_id"
                + ContractDues.LATERAL
                + " CROSS JOIN LATERAL (SELECT 'INTERIM' AS kind, s.sequence_no, s.scheduled_date"
                + " AS due_date, s.created_at AS schedule_created_at FROM"
                + " contract_payment_schedule s WHERE s.contract_id = c.id AND s.installment_type"
                + " = 'INTERIM' AND s.scheduled_amount > "
                + ContractDues.PAID
                + " UNION ALL SELECT 'BALANCE', 0, due.balance_date, pay.balance_created_at WHERE"
                + " due.balance_open UNION ALL SELECT 'MOVE_IN', 0, due.move_in_date,"
                + " CAST(NULL AS timestamptz)) d LEFT JOIN contract_notice_timing n ON"
                + " CAST(:timings AS boolean) AND n.office_id = c.office_id AND n.notice_kind ="
                + " d.kind WHERE c.id > :after AND c.id <= :last AND"
                + ACTIVE
                + " AND d.due_date >= CAST(:today AS date) AND d.due_date >= CAST(:from AS date)"
                + " AND d.due_date <= CAST(:today AS date) + CASE WHEN n.lead_days IS NULL THEN"
                + " CAST(:lead AS integer) ELSE (SELECT max(l.days) FROM unnest(n.lead_days) AS"
                + " l(days)) END ORDER BY c.id, d.kind, d.sequence_no")
        .param("after", after)
        .param("last", last)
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
                    instant(rs.getTimestamp("schedule_created_at"))))
        .list();
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }
}
