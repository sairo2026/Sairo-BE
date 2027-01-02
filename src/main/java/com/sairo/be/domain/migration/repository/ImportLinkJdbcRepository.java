package com.sairo.be.domain.migration.repository;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ImportLinkJdbcRepository {

  public record SavedContracts(
      String dealType,
      long contracts,
      long ended,
      long sellerLinked,
      long buyerLinked,
      long salePrice,
      long depositAmount,
      long monthlyRentAmount) {}

  public record SavedOffers(
      String dealType, long offers, long salePrice, long depositAmount, long monthlyRentAmount) {}

  private final JdbcClient jdbcClient;

  public ImportLinkJdbcRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Map<String, Long> findActiveProperties(
      long officeId, String sourceSystem, Collection<String> sourceIds) {
    return find("PROPERTY", "property", officeId, sourceSystem, sourceIds);
  }

  public Map<String, Long> findActiveCustomers(
      long officeId, String sourceSystem, Collection<String> sourceIds) {
    return find("CUSTOMER", "customer", officeId, sourceSystem, sourceIds);
  }

  private Map<String, Long> find(
      String type, String table, long officeId, String sourceSystem, Collection<String> sourceIds) {
    Map<String, Long> found = new HashMap<>();
    if (sourceIds.isEmpty()) {
      return found;
    }
    jdbcClient
        .sql(
            "SELECT l.source_id, e.id FROM import_record_link l JOIN "
                + table
                + " e ON e.id = l.target_entity_id AND e.office_id = l.office_id"
                + " AND e.deleted_at IS NULL WHERE l.office_id = :officeId"
                + " AND l.source_system = :sourceSystem AND l.source_type = :type"
                + " AND l.target_entity_type = :type"
                + " AND l.source_id = ANY(CAST(:ids AS text[]))")
        .param("officeId", officeId)
        .param("sourceSystem", sourceSystem)
        .param("type", type)
        .param("ids", sourceIds.toArray(String[]::new))
        .query(
            rs -> {
              found.put(rs.getString(1), rs.getLong(2));
            });
    return found;
  }

  public long countByBatch(long batchId) {
    return jdbcClient
        .sql("SELECT count(*) FROM import_record_link WHERE batch_id = :batchId")
        .param("batchId", batchId)
        .query(Long.class)
        .single();
  }

  public List<SavedContracts> sumContracts(long batchId) {
    return jdbcClient
        .sql(
            """
            SELECT r.current_snapshot->>'dealType', count(*),
                   count(*) FILTER (WHERE c.contract_status = 'ENDED'),
                   count(*) FILTER (WHERE EXISTS (SELECT 1 FROM contract_party p
                       WHERE p.contract_id = c.id AND p.side = 'SELLER_LANDLORD'
                         AND p.removed_at IS NULL AND p.customer_id IS NOT NULL)),
                   count(*) FILTER (WHERE EXISTS (SELECT 1 FROM contract_party p
                       WHERE p.contract_id = c.id AND p.side = 'BUYER_TENANT'
                         AND p.removed_at IS NULL AND p.customer_id IS NOT NULL)),
                   coalesce(sum(CAST(r.current_snapshot->>'salePrice' AS bigint)), 0),
                   coalesce(sum(CAST(r.current_snapshot->>'depositAmount' AS bigint)), 0),
                   coalesce(sum(CAST(r.current_snapshot->>'monthlyRentAmount' AS bigint)), 0)
              FROM import_record_link l
              JOIN contract c ON c.id = l.target_entity_id AND c.office_id = l.office_id
              JOIN contract_revision r ON r.contract_id = c.id AND r.revision_no = 1
             WHERE l.batch_id = :batchId AND l.target_entity_type = 'CONTRACT'
             GROUP BY 1 ORDER BY 1
            """)
        .param("batchId", batchId)
        .query(
            (rs, rowNum) ->
                new SavedContracts(
                    rs.getString(1),
                    rs.getLong(2),
                    rs.getLong(3),
                    rs.getLong(4),
                    rs.getLong(5),
                    rs.getLong(6),
                    rs.getLong(7),
                    rs.getLong(8)))
        .list();
  }

  public record SavedCustomer(long version, List<Long> demandIds) {}

  public void recordSavedCustomer(long linkId, long customerId, String roles) {
    jdbcClient
        .sql(
            """
            UPDATE import_record_link SET saved_values = (
              SELECT jsonb_build_object(
                       'customerVersion', c.version,
                       'roles', to_jsonb(string_to_array(CAST(:roles AS text), ',')),
                       'demandIds', (SELECT coalesce(jsonb_agg(d.id ORDER BY d.id), '[]')
                                       FROM customer_demand_condition d
                                      WHERE d.customer_id = c.id))
                FROM customer c WHERE c.id = :customer)
             WHERE id = :link
            """)
        .param("roles", roles)
        .param("customer", customerId)
        .param("link", linkId)
        .update();
  }

  public Map<Long, SavedCustomer> findImportedCustomers(long batchId) {
    Map<Long, SavedCustomer> found = new HashMap<>();
    jdbcClient
        .sql(
            """
            SELECT id, CAST(saved_values->>'customerVersion' AS bigint),
                   ARRAY(SELECT CAST(jsonb_array_elements_text(saved_values->'demandIds') AS bigint))
              FROM import_record_link
             WHERE batch_id = :batchId AND saved_values->>'customerVersion' IS NOT NULL
            """)
        .param("batchId", batchId)
        .query(
            (rs, rowNum) ->
                found.put(
                    rs.getLong(1),
                    new SavedCustomer(rs.getLong(2), List.of((Long[]) rs.getArray(3).getArray()))))
        .list();
    return found;
  }

  public void recordSavedProperty(
      long linkId, long propertyId, String managerKey, String managerIssue, String dealIssue) {
    jdbcClient
        .sql(
            """
            UPDATE import_record_link SET saved_values = (
              SELECT jsonb_build_object(
                       'offerId', o.id, 'dealType', o.deal_type, 'salePrice', o.sale_price,
                       'depositAmount', o.deposit_amount,
                       'monthlyRentAmount', o.monthly_rent_amount,
                       'managerMatched', coalesce(lower(regexp_replace(u.name, '\\s+', '', 'g'))
                                                    = CAST(:manager AS text), false))
                     || jsonb_strip_nulls(jsonb_build_object(
                       'managerIssue', CAST(:managerIssue AS text),
                       'dealIssue', CAST(:dealIssue AS text)))
                FROM property p
                LEFT JOIN property_offer o ON o.property_id = p.id
                LEFT JOIN office_membership m ON m.id = p.managing_membership_id
                LEFT JOIN app_user u ON u.id = m.user_id
               WHERE p.id = :property)
             WHERE id = :link
            """)
        .param("manager", managerKey)
        .param("managerIssue", managerIssue)
        .param("dealIssue", dealIssue)
        .param("property", propertyId)
        .param("link", linkId)
        .update();
  }

  public void recordSavedContract(long linkId, int rowNumber, String customerIssue) {
    jdbcClient
        .sql(
            "UPDATE import_record_link SET saved_values = jsonb_strip_nulls(jsonb_build_object("
                + "'rowNumber', CAST(:row AS integer), 'customerIssue', CAST(:issue AS text)))"
                + " WHERE id = :link")
        .param("row", rowNumber)
        .param("issue", customerIssue)
        .param("link", linkId)
        .update();
  }

  public Integer findSavedContractRow(long linkId) {
    return jdbcClient
        .sql(
            "SELECT CAST(saved_values->>'rowNumber' AS integer) FROM import_record_link"
                + " WHERE id = :link AND saved_values->>'rowNumber' IS NOT NULL")
        .param("link", linkId)
        .query(Integer.class)
        .optional()
        .orElse(null);
  }

  public List<Integer> findContractRowsToLink(long batchId) {
    return jdbcClient
        .sql(
            "SELECT CAST(saved_values->>'rowNumber' AS integer) FROM import_record_link"
                + " WHERE batch_id = :batchId"
                + " AND saved_values->>'customerIssue' = 'CUSTOMER_LINK_REQUIRED'")
        .param("batchId", batchId)
        .query(Integer.class)
        .list();
  }

  public long countContractsWithNameOnly(long batchId) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM import_record_link WHERE batch_id = :batchId"
                + " AND saved_values->>'customerIssue' = 'CUSTOMER_NOT_LINKED'")
        .param("batchId", batchId)
        .query(Long.class)
        .single();
  }

  public Long findImportedOffer(long linkId) {
    return jdbcClient
        .sql(
            "SELECT CAST(saved_values->>'offerId' AS bigint) FROM import_record_link"
                + " WHERE id = :link AND saved_values->>'offerId' IS NOT NULL")
        .param("link", linkId)
        .query(Long.class)
        .optional()
        .orElse(null);
  }

  public List<SavedOffers> sumOffers(long batchId) {
    return jdbcClient
        .sql(
            """
            SELECT saved_values->>'dealType', count(*),
                   coalesce(sum(CAST(saved_values->>'salePrice' AS bigint)), 0),
                   coalesce(sum(CAST(saved_values->>'depositAmount' AS bigint)), 0),
                   coalesce(sum(CAST(saved_values->>'monthlyRentAmount' AS bigint)), 0)
              FROM import_record_link
             WHERE batch_id = :batchId AND saved_values->>'dealType' IS NOT NULL
             GROUP BY 1 ORDER BY 1
            """)
        .param("batchId", batchId)
        .query(
            (rs, rowNum) ->
                new SavedOffers(
                    rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)))
        .list();
  }

  public boolean mapsPropertyDeal(long batchId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM import_mapping_version v JOIN import_mapping_item i"
                + " ON i.mapping_version_id = v.id WHERE v.import_batch_id = :batchId"
                + " AND i.target_field IN ('propertyDealType', 'propertyManagerName'))")
        .param("batchId", batchId)
        .query(Boolean.class)
        .single();
  }

  public record MarkedRows(
      long managerNotFound, long managerAmbiguous, long managerUnavailable, long dealNotSaved) {

    public long managerUnresolved() {
      return managerNotFound + managerAmbiguous + managerUnavailable;
    }
  }

  public MarkedRows countMarked(long batchId) {
    return jdbcClient
        .sql(
            """
            SELECT count(*) FILTER (WHERE saved_values->>'managerIssue' = 'MANAGER_NOT_FOUND'),
                   count(*) FILTER (WHERE saved_values->>'managerIssue' = 'MANAGER_AMBIGUOUS'),
                   count(*) FILTER (WHERE saved_values->>'managerIssue' = 'MANAGER_UNAVAILABLE'),
                   count(*) FILTER (WHERE saved_values->>'dealIssue' IS NOT NULL)
              FROM import_record_link
             WHERE batch_id = :batchId AND saved_values IS NOT NULL
            """)
        .param("batchId", batchId)
        .query(
            (rs, rowNum) ->
                new MarkedRows(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
        .single();
  }

  public record FileMarks(
      long batchId,
      long managerUnresolved,
      long dealNotSaved,
      long customerLinkRequired,
      long customerNameOnly) {

    public boolean any() {
      return managerUnresolved + dealNotSaved + customerLinkRequired + customerNameOnly > 0;
    }
  }

  public List<FileMarks> countMarkedFiles(long sessionId, long after, int limit) {
    return jdbcClient
        .sql(
            """
            SELECT b.id, m.manager, m.deal, m.link_required, m.name_only
              FROM (SELECT id, status FROM import_batch
                     WHERE session_id = :session AND id > :after ORDER BY id LIMIT :limit) b
             CROSS JOIN LATERAL (
               SELECT count(*) FILTER (WHERE saved_values->>'managerIssue' IN (
                        'MANAGER_NOT_FOUND', 'MANAGER_AMBIGUOUS', 'MANAGER_UNAVAILABLE')) AS manager,
                      count(*) FILTER (WHERE saved_values->>'dealIssue' IS NOT NULL) AS deal,
                      count(*) FILTER (WHERE saved_values->>'customerIssue'
                        = 'CUSTOMER_LINK_REQUIRED') AS link_required,
                      count(*) FILTER (WHERE saved_values->>'customerIssue'
                        = 'CUSTOMER_NOT_LINKED') AS name_only
                 FROM import_record_link l
                WHERE l.batch_id = b.id AND l.saved_values IS NOT NULL
                  AND b.status NOT IN ('EXECUTING', 'CANCELLED')) m
             ORDER BY b.id
            """)
        .param("session", sessionId)
        .param("after", after)
        .param("limit", limit)
        .query(
            (rs, rowNum) ->
                new FileMarks(
                    rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)))
        .list();
  }

  public long countNamedManagers(long batchId) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM import_record_link WHERE batch_id = :batchId"
                + " AND saved_values->>'managerMatched' = 'true'")
        .param("batchId", batchId)
        .query(Long.class)
        .single();
  }
}
