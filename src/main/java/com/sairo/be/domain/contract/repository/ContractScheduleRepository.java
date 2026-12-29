package com.sairo.be.domain.contract.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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

  private static final String PAID =
      "COALESCE((SELECT sum(t.actual_amount) FROM contract_payment_transaction t WHERE"
          + " t.schedule_id = s.id AND NOT EXISTS (SELECT 1 FROM contract_payment_transaction x"
          + " WHERE x.supersedes_transaction_id = t.id)), 0)";

  private static final String BALANCE_INSTALLMENTS =
      " FROM contract_payment_schedule s WHERE s.contract_id = c.id AND s.installment_type ="
          + " 'BALANCE'";

  private static final String BALANCE_DATE =
      "CASE WHEN c.balance_due_date IS NOT NULL AND NOT EXISTS (SELECT 1"
          + BALANCE_INSTALLMENTS
          + " AND s.scheduled_amount <= "
          + PAID
          + ") THEN c.balance_due_date ELSE COALESCE((SELECT min(s.scheduled_date)"
          + BALANCE_INSTALLMENTS
          + " AND s.scheduled_amount > "
          + PAID
          + "), c.balance_due_date, (SELECT max(s.scheduled_date)"
          + BALANCE_INSTALLMENTS
          + ")) END";

  private static final String ACTIVE =
      " c.contract_status = 'SIGNED' AND c.duplicate_excluded_at IS NULL";

  private final JdbcClient jdbcClient;

  public ContractScheduleRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<Installment> installments(Long contractId) {
    return jdbcClient
        .sql(
            "SELECT s.installment_type, s.sequence_no, s.scheduled_date, s.scheduled_amount, "
                + PAID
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

  public List<Long> missingWorkTargets(LocalDate today, int limit) {
    return jdbcClient
        .sql(
            "SELECT c.id FROM contract c WHERE"
                + ACTIVE
                + " AND ((c.deal_type IN ('JEONSE','MONTHLY') AND c.previous_contract_id IS NULL"
                + " AND c.lease_start_date >= :today AND NOT EXISTS (SELECT 1 FROM task t WHERE"
                + " t.office_id = c.office_id AND t.source_type = 'CONTRACT_MOVE_IN' AND"
                + " t.source_id = c.id)) OR (EXISTS (SELECT 1 FROM contract_payment_schedule s"
                + " WHERE s.contract_id = c.id AND s.installment_type = 'INTERIM' AND"
                + " s.scheduled_date IS NOT NULL AND s.scheduled_amount > "
                + PAID
                + ") AND NOT EXISTS (SELECT 1 FROM task t WHERE t.office_id = c.office_id AND"
                + " t.source_type = 'CONTRACT_INTERIM' AND t.source_id = c.id))) ORDER BY c.id"
                + " LIMIT :limit")
        .param("today", today)
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public boolean lockContract(Long contractId) {
    return jdbcClient
        .sql("SELECT id FROM contract WHERE id = :contract FOR UPDATE")
        .param("contract", contractId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  public List<NoticeTarget> noticeTargets(LocalDate today, LocalDate until) {
    return noticeTargets(null, today, until);
  }

  public List<NoticeTarget> noticeTargets(Long contractId, LocalDate today, LocalDate until) {
    String scope = contractId == null ? ACTIVE : ACTIVE + " AND c.id = :contract";
    String columns =
        "SELECT c.id AS contract_id, c.office_id, p.name AS property_name,"
            + " c.managing_membership_id, ";
    var query =
        jdbcClient
            .sql(
                columns
                    + "'INTERIM' AS kind, s.sequence_no, s.scheduled_date AS due_date, s.created_at"
                    + " AS schedule_created_at FROM contract_payment_schedule s JOIN contract c ON"
                    + " c.id = s.contract_id JOIN property p ON p.id = c.property_id WHERE"
                    + " s.installment_type = 'INTERIM' AND s.scheduled_date BETWEEN :today AND"
                    + " :until AND s.scheduled_amount > "
                    + PAID
                    + " AND"
                    + scope
                    + " UNION ALL SELECT b.* FROM ("
                    + columns
                    + "'BALANCE' AS kind, 0 AS sequence_no, "
                    + BALANCE_DATE
                    + " AS due_date, (SELECT"
                    + " max(s.created_at) FROM contract_payment_schedule s WHERE s.contract_id ="
                    + " c.id AND s.installment_type = 'BALANCE') AS schedule_created_at FROM"
                    + " contract c JOIN property p ON p.id = c.property_id WHERE"
                    + " c.settlement_status NOT IN ('COMPLETE','NONE') AND"
                    + scope
                    + ") b WHERE b.due_date BETWEEN :today AND :until UNION ALL "
                    + columns
                    + "'MOVE_IN' AS kind, 0 AS sequence_no, c.lease_start_date AS due_date,"
                    + " CAST(NULL AS TIMESTAMPTZ) AS schedule_created_at FROM contract c JOIN"
                    + " property p ON p.id = c.property_id WHERE c.deal_type IN"
                    + " ('JEONSE','MONTHLY') AND c.previous_contract_id IS NULL AND"
                    + " c.lease_start_date BETWEEN :today AND :until AND"
                    + scope
                    + " ORDER BY contract_id, kind, sequence_no")
            .param("today", today)
            .param("until", until);
    if (contractId != null) {
      query = query.param("contract", contractId);
    }
    return query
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
