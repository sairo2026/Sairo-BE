package com.sairo.be.domain.home.repository;

import java.time.LocalDate;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 계약 업무의 원천(contract와 매물명)을 읽기만 한다. 계약 도메인 코드에 기대지 않으려고 JDBC로 읽는다. */
@Profile("!migrate")
@Repository
public class ContractTaskSourceRepository {

  public record ContractSource(
      Long contractId,
      Long officeId,
      Long propertyId,
      String propertyName,
      Long managerMembershipId,
      String dealType,
      String contractStatus,
      boolean excluded,
      LocalDate balanceDueDate,
      LocalDate leaseEndDate) {}

  public record ContractSchedule(
      LocalDate moveInDate,
      LocalDate balanceDate,
      boolean balanceSettled,
      boolean interimScheduled,
      Integer interimSequence,
      LocalDate interimDate) {}

  private static final String UNPAID =
      " s.scheduled_amount > COALESCE((SELECT sum(t.actual_amount) FROM"
          + " contract_payment_transaction t WHERE t.schedule_id = s.id AND NOT EXISTS (SELECT 1"
          + " FROM contract_payment_transaction x WHERE x.supersedes_transaction_id = t.id)), 0)";

  private static final String BALANCE_INSTALLMENTS =
      " FROM contract_payment_schedule s WHERE s.contract_id = c.id AND s.installment_type ="
          + " 'BALANCE'";

  private static final String BALANCE_DATE =
      "CASE WHEN c.balance_due_date IS NOT NULL AND NOT EXISTS (SELECT 1"
          + BALANCE_INSTALLMENTS
          + " AND NOT ("
          + UNPAID
          + ")) THEN c.balance_due_date ELSE COALESCE((SELECT min(s.scheduled_date)"
          + BALANCE_INSTALLMENTS
          + " AND"
          + UNPAID
          + "), c.balance_due_date, (SELECT max(s.scheduled_date)"
          + BALANCE_INSTALLMENTS
          + ")) END";

  private final JdbcClient jdbcClient;

  public ContractTaskSourceRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<ContractSource> find(Long contractId) {
    return jdbcClient
        .sql(
            "SELECT c.id, c.office_id, c.property_id, p.name, c.managing_membership_id,"
                + " c.deal_type, c.contract_status, c.duplicate_excluded_at IS NOT NULL AS"
                + " excluded, c.balance_due_date, c.lease_end_date FROM contract c JOIN property"
                + " p ON p.id = c.property_id WHERE c.id = :id")
        .param("id", contractId)
        .query(
            (rs, rowNum) ->
                new ContractSource(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getLong("property_id"),
                    rs.getString("name"),
                    rs.getLong("managing_membership_id"),
                    rs.getString("deal_type"),
                    rs.getString("contract_status"),
                    rs.getBoolean("excluded"),
                    rs.getObject("balance_due_date", LocalDate.class),
                    rs.getObject("lease_end_date", LocalDate.class)))
        .optional();
  }

  public ContractSchedule schedule(Long contractId) {
    return jdbcClient
        .sql(
            "SELECT CASE WHEN c.deal_type IN ('JEONSE','MONTHLY') AND c.previous_contract_id IS"
                + " NULL THEN c.lease_start_date END AS move_in_date,"
                + " "
                + BALANCE_DATE
                + " AS balance_date, c.settlement_status IN"
                + " ('COMPLETE','NONE') AS balance_settled, EXISTS (SELECT 1 FROM"
                + " contract_payment_schedule i WHERE i.contract_id = c.id AND i.installment_type"
                + " = 'INTERIM' AND i.scheduled_date IS NOT NULL) AS interim_scheduled,"
                + " n.sequence_no, n.scheduled_date FROM contract c LEFT JOIN LATERAL (SELECT"
                + " s.sequence_no, s.scheduled_date FROM contract_payment_schedule s WHERE"
                + " s.contract_id = c.id AND s.installment_type = 'INTERIM' AND s.scheduled_date"
                + " IS NOT NULL AND"
                + UNPAID
                + " ORDER BY s.scheduled_date, s.sequence_no LIMIT 1) n ON true WHERE c.id = :id")
        .param("id", contractId)
        .query(
            (rs, rowNum) ->
                new ContractSchedule(
                    rs.getObject("move_in_date", LocalDate.class),
                    rs.getObject("balance_date", LocalDate.class),
                    rs.getBoolean("balance_settled"),
                    rs.getBoolean("interim_scheduled"),
                    rs.getObject("sequence_no", Integer.class),
                    rs.getObject("scheduled_date", LocalDate.class)))
        .single();
  }
}
