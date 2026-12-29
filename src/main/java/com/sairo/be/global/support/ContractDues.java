package com.sairo.be.global.support;

import com.sairo.be.global.config.ContractFollowupSettings;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ContractDues {

  public record Due(
      boolean balanceOpen,
      LocalDate balanceDate,
      Integer balanceSequence,
      boolean interimSettled,
      LocalDate interimDate,
      Integer interimSequence,
      LocalDate moveInDate,
      boolean moveInExpected) {}

  public static final String PAID =
      "COALESCE((SELECT sum(t.actual_amount) FROM contract_payment_transaction t WHERE"
          + " t.schedule_id = s.id AND NOT EXISTS (SELECT 1 FROM contract_payment_transaction x"
          + " WHERE x.supersedes_transaction_id = t.id)), 0)";

  public static final String LATERAL =
      " "
          + """
          CROSS JOIN LATERAL (
           SELECT count(*) FILTER (WHERE i.kind = 'BALANCE') AS balances,
             count(*) FILTER (WHERE i.kind = 'BALANCE' AND i.unpaid) AS unpaid_balances,
             max(i.scheduled_date) FILTER (WHERE i.kind = 'BALANCE') AS last_balance_date,
             max(i.paid_at) FILTER (WHERE i.kind = 'BALANCE') AS balance_paid_at,
             (array_agg(i.scheduled_date ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'BALANCE' AND i.next))[1] AS balance_date,
             (array_agg(i.sequence_no ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'BALANCE' AND i.next))[1] AS balance_sequence,
             (array_agg(i.created_at ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'BALANCE' AND i.next))[1] AS balance_created_at,
             count(*) FILTER (WHERE i.kind = 'INTERIM') AS interims,
             count(*) FILTER (WHERE i.kind = 'INTERIM' AND i.unpaid) AS unpaid_interims,
             (array_agg(i.scheduled_date ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'INTERIM' AND i.next))[1] AS interim_date,
             (array_agg(i.sequence_no ORDER BY i.passed, i.scheduled_date, i.sequence_no)
               FILTER (WHERE i.kind = 'INTERIM' AND i.next))[1] AS interim_sequence
           FROM (
             SELECT r.*, r.unpaid AND r.scheduled_date IS NOT NULL AS next,
               r.scheduled_date < CAST(:from AS date) AS passed
             FROM (
               SELECT s.installment_type AS kind, s.sequence_no, s.scheduled_date, s.created_at,
                 s.scheduled_amount >\
          """
          + PAID
          + """
           AS unpaid,
                  (SELECT max(t.confirmed_at) FROM contract_payment_transaction t
                    WHERE t.schedule_id = s.id) AS paid_at
                FROM contract_payment_schedule s WHERE s.contract_id = c.id
              ) r
            ) i
          ) pay
          CROSS JOIN LATERAL (
            SELECT c.settlement_status NOT IN ('COMPLETE','NONE')
                AND (pay.balances = 0 OR pay.unpaid_balances > 0 OR COALESCE((
                  SELECT h.change_origin IS DISTINCT FROM 'AUTO' AND h.created_at > pay.balance_paid_at
                  FROM contract_status_history h
                  WHERE h.contract_id = c.id AND h.track = 'SETTLEMENT'
                  ORDER BY h.id DESC LIMIT 1), false)) AS balance_open,
              COALESCE(pay.balance_date, c.balance_due_date, pay.last_balance_date) AS balance_date,
              pay.interims > 0 AND pay.unpaid_interims = 0 AS interim_settled,
              CASE WHEN c.deal_type IN ('JEONSE','MONTHLY') AND c.previous_contract_id IS NULL
                THEN c.lease_start_date END AS move_in_date,
              COALESCE(c.lease_start_date >= CAST(:from AS date)
                AND (c.lease_start_date >= CAST(:today AS date)
                  OR (c.lease_start_date >= CAST(:today AS date) - 7
                    AND CAST(c.created_at AT TIME ZONE 'Asia/Seoul' AS date) <= c.lease_start_date)),
                false) AS move_in_expected
          ) due
          """;

  private final JdbcClient jdbcClient;
  private final ContractFollowupSettings settings;

  public ContractDues(JdbcClient jdbcClient, ContractFollowupSettings settings) {
    this.jdbcClient = jdbcClient;
    this.settings = settings;
  }

  public Due find(Long contractId, LocalDate today) {
    return jdbcClient
        .sql(
            "SELECT due.balance_open, due.balance_date, pay.balance_sequence,"
                + " due.interim_settled, pay.interim_date, pay.interim_sequence,"
                + " due.move_in_date, due.move_in_expected FROM contract c"
                + LATERAL
                + " WHERE c.id = :contract")
        .param("contract", contractId)
        .param("from", settings.from())
        .param("today", today)
        .query(
            (rs, rowNum) ->
                new Due(
                    rs.getBoolean("balance_open"),
                    rs.getObject("balance_date", LocalDate.class),
                    rs.getObject("balance_sequence", Integer.class),
                    rs.getBoolean("interim_settled"),
                    rs.getObject("interim_date", LocalDate.class),
                    rs.getObject("interim_sequence", Integer.class),
                    rs.getObject("move_in_date", LocalDate.class),
                    rs.getBoolean("move_in_expected")))
        .single();
  }
}
