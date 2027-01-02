package com.sairo.be.domain.contract.repository;

import com.sairo.be.global.support.ImportedRecordBlocker;
import com.sairo.be.global.support.ImportedRecordState;
import com.sairo.be.global.support.RecentRecords;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ContractImportRepository {

  public record ExistingRow(
      long contractId, long propertyId, LocalDate signedDate, String dealType, String buyerName) {}

  private final JdbcClient jdbcClient;

  public ContractImportRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void markImported(long contractId) {
    jdbcClient
        .sql("UPDATE contract SET imported = true WHERE id = :id")
        .param("id", contractId)
        .update();
  }

  public List<ExistingRow> findExisting(long officeId, Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            SELECT id, property_id, signed_date, deal_type, buyer_tenant_name
              FROM contract
             WHERE office_id = :officeId AND property_id = ANY(CAST(:propertyIds AS bigint[]))
               AND contract_status NOT IN ('DRAFT', 'CANCELLED', 'VOID')
               AND duplicate_excluded_at IS NULL
             ORDER BY id
            """)
        .param("officeId", officeId)
        .param("propertyIds", propertyIds.toArray(Long[]::new))
        .query(
            (rs, rowNum) ->
                new ExistingRow(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getObject(3, LocalDate.class),
                    rs.getString(4),
                    rs.getString(5)))
        .list();
  }

  public boolean lockImported(long officeId, long contractId) {
    return jdbcClient
        .sql(
            "SELECT id FROM contract WHERE id = :id AND office_id = :officeId AND imported"
                + " FOR UPDATE")
        .param("id", contractId)
        .param("officeId", officeId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  public void linkCustomer(long contractId, String side, String nameKey, long customerId) {
    jdbcClient
        .sql(
            """
            UPDATE contract_party SET customer_id = :customer
             WHERE contract_id = :id AND side = :side AND sequence_no = 1
               AND removed_at IS NULL AND customer_id IS NULL
               AND lower(regexp_replace(name, '\\s+', '', 'g')) = :name
            """)
        .param("customer", customerId)
        .param("id", contractId)
        .param("side", side)
        .param("name", nameKey)
        .update();
  }

  public void lockTasks(long officeId, Collection<Long> contractIds) {
    jdbcClient
        .sql(
            """
            SELECT id FROM task
             WHERE office_id = :officeId
               AND source_type IN ('CONTRACT_BALANCE', 'CONTRACT_MATURITY',
                                   'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')
               AND source_id = ANY(CAST(:contractIds AS bigint[]))
             ORDER BY id FOR UPDATE
            """)
        .param("officeId", officeId)
        .param("contractIds", contractIds.toArray(Long[]::new))
        .query(Long.class)
        .list();
  }

  public ImportedRecordState inspect(long officeId, long contractId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (SELECT 1 FROM contract_document WHERE contract_id = c.id),
                   c.version > 1 OR c.duplicate_excluded_at IS NOT NULL
                   OR EXISTS (SELECT 1 FROM contract_fee WHERE contract_id = c.id)
                   OR EXISTS (SELECT 1 FROM contract_payment_schedule WHERE contract_id = c.id)
                   OR EXISTS (SELECT 1 FROM contract_revision
                               WHERE contract_id = c.id AND revision_no > 1)
                   OR EXISTS (SELECT 1 FROM contract_followup_task
                               WHERE contract_id = c.id AND submitted)
                   OR EXISTS (SELECT 1 FROM contract WHERE previous_contract_id = c.id)
                   OR EXISTS (SELECT 1 FROM contract WHERE duplicate_of_contract_id = c.id)
                   OR EXISTS (SELECT 1 FROM task t WHERE t.office_id = c.office_id
                               AND t.source_id = c.id
                               AND t.source_type IN ('CONTRACT_BALANCE', 'CONTRACT_MATURITY',
                                                     'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')
                               AND (t.status <> 'TODO' OR t.version > 1))
              FROM contract c WHERE c.id = :id AND c.office_id = :officeId
            """)
        .param("id", contractId)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) -> {
              if (rs.getBoolean(1)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.LEGAL_RETENTION);
              }
              return rs.getBoolean(2)
                  ? ImportedRecordState.blockedBy(ImportedRecordBlocker.FOLLOW_UP_EDIT)
                  : ImportedRecordState.removable();
            })
        .optional()
        .orElse(ImportedRecordState.missing());
  }

  public void remove(long officeId, long contractId) {
    jdbcClient
        .sql(
            "DELETE FROM task WHERE office_id = :officeId AND source_id = :id"
                + " AND source_type IN ('CONTRACT_BALANCE', 'CONTRACT_MATURITY',"
                + " 'CONTRACT_INTERIM', 'CONTRACT_MOVE_IN')")
        .param("officeId", officeId)
        .param("id", contractId)
        .update();
    for (String sql :
        List.of(
            "DELETE FROM contract_followup_task WHERE contract_id = :id",
            "DELETE FROM contract_status_history WHERE contract_id = :id",
            "DELETE FROM contract_revision WHERE contract_id = :id",
            "DELETE FROM contract_party WHERE contract_id = :id",
            "DELETE FROM contract WHERE id = :id")) {
      jdbcClient.sql(sql).param("id", contractId).update();
    }
    RecentRecords.forget(jdbcClient, "CONTRACT", officeId, contractId);
  }
}
