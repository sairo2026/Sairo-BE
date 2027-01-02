package com.sairo.be.global.support;

import com.sairo.be.global.config.ContractFollowupSettings;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ContractDues {

  public enum State {
    OPEN,
    DONE,
    SKIPPED,
    NONE
  }

  public enum Action {
    KEEP,
    CREATE,
    OPEN,
    FINISH,
    CANCEL
  }

  public record Work(
      String status,
      LocalDate dueDate,
      Instant completedAt,
      boolean completedAutomatically,
      Integer completedSequence) {}

  public record Step(
      State state, LocalDate date, Integer sequence, Instant registeredAt, boolean creatable) {

    public Action next(Work work, Step before, LocalDate from) {
      if (work == null) {
        return state == State.OPEN && creatable ? Action.CREATE : Action.KEEP;
      }
      boolean todo = "TODO".equals(work.status());
      return switch (state) {
        case OPEN -> followed(work, before) ? Action.KEEP : Action.OPEN;
        case DONE -> todo ? Action.FINISH : Action.KEEP;
        case NONE -> todo ? Action.CANCEL : Action.KEEP;
        case SKIPPED ->
            !todo || date.equals(work.dueDate())
                ? Action.KEEP
                : work.dueDate().isBefore(from) ? Action.OPEN : Action.CANCEL;
      };
    }

    private boolean followed(Work work, Step before) {
      return switch (work.status()) {
        case "TODO" -> date.equals(work.dueDate());
        case "DONE" -> !work.completedAutomatically() && !anotherInstallment(work, before);
        default -> false;
      };
    }

    private boolean anotherInstallment(Work work, Step before) {
      if (sequence == null) {
        return false;
      }
      boolean moved =
          before != null && before.sequence != null && !before.sequence.equals(sequence);
      return moved
          || (work.completedAt() != null && registeredAt.isAfter(work.completedAt()))
          || (work.completedSequence() != null && !work.completedSequence().equals(sequence));
    }
  }

  public record Due(
      boolean balanceOpen,
      LocalDate balanceDate,
      long balances,
      Step balance,
      Step interim,
      Step moveIn) {}

  public static final String ACTIVE =
      " c.contract_status = 'SIGNED' AND c.duplicate_excluded_at IS NULL";

  public static final String PAID =
      "COALESCE((SELECT sum(t.actual_amount) FROM contract_payment_transaction t WHERE"
          + " t.schedule_id = s.id AND NOT EXISTS (SELECT 1 FROM contract_payment_transaction x"
          + " WHERE x.supersedes_transaction_id = t.id)), 0)";

  private static final String OPENING =
      " "
          + """
          CROSS JOIN LATERAL (
            SELECT CASE WHEN c.imported THEN GREATEST(CAST(:from AS date),
                CAST(c.created_at AT TIME ZONE 'Asia/Seoul' AS date))
              ELSE CAST(:from AS date) END AS since
          ) opening
          """;

  public static final String LATERAL =
      OPENING
          + """
          CROSS JOIN LATERAL (
           SELECT count(*) FILTER (WHERE i.kind = 'BALANCE') AS balances,
             count(*) FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid) AS unpaid_balances,
             count(*) FILTER (WHERE i.kind = 'BALANCE' AND i.current) AS current_balances,
             count(*) FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid AND NOT i.passed)
               AS due_balances,
             max(i.scheduled_date) FILTER (WHERE i.kind = 'BALANCE') AS last_balance_date,
             max(i.paid_at) FILTER (WHERE i.kind = 'BALANCE') AS balance_paid_at,
             min(i.scheduled_date) FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid AND i.passed)
               AS passed_balance_date,
             (array_agg(i.scheduled_date ORDER BY i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid AND i.current))[1] AS balance_date,
             (array_agg(i.sequence_no ORDER BY i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid AND i.current))[1]
               AS balance_sequence,
             (array_agg(i.created_at ORDER BY i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid AND i.current))[1]
               AS balance_created_at,
             count(*) FILTER (WHERE i.kind = 'INTERIM') AS interims,
             count(*) FILTER (WHERE i.kind = 'INTERIM' AND i.unpaid) AS unpaid_interims,
             count(*) FILTER (WHERE i.kind = 'INTERIM' AND i.current) AS current_interims,
             count(*) FILTER (WHERE i.kind = 'INTERIM' AND i.unpaid AND NOT i.passed)
               AS due_interims,
             (array_agg(i.scheduled_date ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'INTERIM' AND i.unpaid AND i.dated))[1] AS interim_date,
             (array_agg(i.sequence_no ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'INTERIM' AND i.unpaid AND i.dated))[1]
               AS interim_sequence,
             (array_agg(i.created_at ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'INTERIM' AND i.unpaid AND i.dated))[1]
               AS interim_created_at
           FROM (
             SELECT s.installment_type AS kind, s.sequence_no, s.scheduled_date, s.created_at,
               s.scheduled_date IS NOT NULL AS dated,
               COALESCE(s.scheduled_date >= opening.since, false) AS current,
               COALESCE(s.scheduled_date < opening.since, false) AS passed,
               s.scheduled_amount >\
          """
          + PAID
          + """
           AS unpaid,
               (SELECT max(t.confirmed_at) FROM contract_payment_transaction t
                 WHERE t.schedule_id = s.id) AS paid_at
             FROM contract_payment_schedule s WHERE s.contract_id = c.id
           ) i
          ) pay
          CROSS JOIN LATERAL (
            SELECT CASE WHEN c.settlement_status = 'COMPLETE' AND pay.unpaid_balances > 0
              THEN COALESCE((
                SELECT h.change_origin = 'AUTO' FROM contract_status_history h
                WHERE h.contract_id = c.id AND h.track = 'SETTLEMENT'
                ORDER BY h.id DESC LIMIT 1), false)
              ELSE false END AS outdated
            OFFSET 0
          ) settlement
          CROSS JOIN LATERAL (
            SELECT c.contract_status = 'SIGNED' AND c.duplicate_excluded_at IS NULL AS active,
              c.settlement_status NOT IN ('COMPLETE','NONE') OR settlement.outdated AS unsettled,
              pay.balances > 0 AND pay.due_balances = 0
                AND c.settlement_status NOT IN ('COMPLETE','NONE') AND COALESCE((
                  SELECT h.change_origin IS DISTINCT FROM 'AUTO'
                    AND h.created_at > pay.balance_paid_at
                  FROM contract_status_history h
                  WHERE h.contract_id = c.id AND h.track = 'SETTLEMENT'
                  ORDER BY h.id DESC LIMIT 1), false) AS reopened,
              CASE WHEN c.deal_type IN ('JEONSE','MONTHLY') AND c.previous_contract_id IS NULL
                THEN c.lease_start_date END AS move_in_date
            OFFSET 0
          ) base
          CROSS JOIN LATERAL (
            SELECT base.unsettled
                AND (pay.balances = 0 OR pay.unpaid_balances > 0 OR base.reopened)
                AS balance_open,
              COALESCE(pay.balance_date, c.balance_due_date,
                CASE WHEN base.reopened THEN pay.last_balance_date END) AS balance_date,
              CASE WHEN pay.interims = 0 THEN 'NONE'
                WHEN pay.due_interims > 0 THEN
                  CASE WHEN pay.interim_date >= opening.since THEN 'OPEN' ELSE 'NONE' END
                WHEN pay.unpaid_interims = 0 OR pay.current_interims > 0 THEN 'DONE'
                ELSE 'SKIPPED' END AS interim_state
          ) money
          CROSS JOIN LATERAL (
            SELECT CASE WHEN NOT base.active THEN 'NONE'
                WHEN NOT money.balance_open THEN 'DONE'
                WHEN pay.balance_date IS NULL AND pay.current_balances > 0
                  AND pay.due_balances = 0 AND NOT base.reopened THEN 'DONE'
                WHEN money.balance_date IS NULL THEN 'NONE'
                WHEN money.balance_date >= opening.since THEN 'OPEN'
                ELSE 'SKIPPED' END AS balance_state,
              money.balance_date,
              CASE WHEN base.active THEN money.interim_state ELSE 'NONE' END AS interim_state,
              pay.interim_date,
              pay.interim_sequence,
              CASE WHEN NOT base.active OR base.move_in_date IS NULL THEN 'NONE'
                WHEN base.move_in_date >= CAST(:from AS date) THEN 'OPEN'
                ELSE 'SKIPPED' END AS move_in_state,
              base.move_in_date,
              COALESCE(base.move_in_date >= CAST(:today AS date)
                OR (base.move_in_date >= CAST(:today AS date) - 7
                  AND CAST(c.created_at AT TIME ZONE 'Asia/Seoul' AS date) <= base.move_in_date),
                false) AS move_in_creatable,
              money.balance_open,
              COALESCE(pay.balance_date,
                CASE WHEN c.balance_due_date >= opening.since
                    AND NOT (pay.current_balances > 0 AND pay.due_balances = 0)
                  THEN c.balance_due_date END, pay.passed_balance_date, c.balance_due_date,
                pay.last_balance_date) AS shown_balance_date
          ) step
          """;

  public static final String COLUMNS =
      "step.balance_open, step.shown_balance_date, step.balance_state, step.balance_date,"
          + " pay.balances, pay.balance_sequence, pay.balance_created_at,"
          + " step.interim_state, step.interim_date, step.interim_sequence, pay.interim_created_at,"
          + " step.move_in_state, step.move_in_date, step.move_in_creatable";

  private static final String SEQUENCE_AT =
      """
      CASE WHEN %1$s >= CAST(CAST(:from AS date) AS timestamp) AT TIME ZONE 'Asia/Seoul'
        THEN COALESCE((
          SELECT s.sequence_no FROM contract_payment_schedule s
          WHERE s.contract_id = c.id AND s.installment_type = '%2$s'
            AND s.scheduled_date IS NOT NULL AND s.created_at <= %1$s
            AND s.scheduled_amount > COALESCE((
              SELECT sum(t.actual_amount) FROM contract_payment_transaction t
              WHERE t.schedule_id = s.id AND t.confirmed_at <= %1$s AND NOT EXISTS (
                SELECT 1 FROM contract_payment_transaction x
                WHERE x.supersedes_transaction_id = t.id AND x.confirmed_at <= %1$s)), 0)
          ORDER BY s.scheduled_date < opening.since, s.scheduled_date, s.sequence_no
          LIMIT 1), 0) END\
      """;

  private final JdbcClient jdbcClient;
  private final ContractFollowupSettings settings;

  public ContractDues(JdbcClient jdbcClient, ContractFollowupSettings settings) {
    this.jdbcClient = jdbcClient;
    this.settings = settings;
  }

  public Due find(Long contractId, LocalDate today) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM contract c" + LATERAL + " WHERE c.id = :contract")
        .param("contract", contractId)
        .param("from", settings.from())
        .param("today", today)
        .query((rs, rowNum) -> due(rs))
        .single();
  }

  public static String sequenceAt(String installmentType, String at) {
    return SEQUENCE_AT.formatted(at, installmentType);
  }

  public Integer sequenceAt(Long contractId, String installmentType, Instant at) {
    return jdbcClient
        .sql(
            "SELECT "
                + sequenceAt(installmentType, "CAST(:at AS timestamptz)")
                + " AS sequence FROM contract c"
                + OPENING
                + " WHERE c.id = :contract")
        .param("contract", contractId)
        .param("from", settings.from())
        .param("at", Timestamp.from(at))
        .query((rs, rowNum) -> Optional.ofNullable(rs.getObject("sequence", Integer.class)))
        .single()
        .orElse(null);
  }

  public static Due due(ResultSet rs) throws SQLException {
    return new Due(
        rs.getBoolean("balance_open"),
        rs.getObject("shown_balance_date", LocalDate.class),
        rs.getLong("balances"),
        step(
            rs,
            "balance",
            rs.getObject("balance_sequence", Integer.class),
            instant(rs, "balance_created_at"),
            true),
        step(
            rs,
            "interim",
            rs.getObject("interim_sequence", Integer.class),
            instant(rs, "interim_created_at"),
            true),
        step(rs, "move_in", null, null, rs.getBoolean("move_in_creatable")));
  }

  private static Step step(
      ResultSet rs, String kind, Integer sequence, Instant registeredAt, boolean creatable)
      throws SQLException {
    return new Step(
        State.valueOf(rs.getString(kind + "_state")),
        rs.getObject(kind + "_date", LocalDate.class),
        sequence,
        registeredAt,
        creatable);
  }

  public static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
