package com.sairo.be.domain.property.repository;

import com.sairo.be.global.support.ImportedRecordBlocker;
import com.sairo.be.global.support.ImportedRecordState;
import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyImportRepository {

  public record MatchRow(
      long propertyId, String normalizedAddress, String normalizedAddressDetail) {}

  public record AddressRow(String addressKey, String detailKey, long propertyId) {}

  private final JdbcClient jdbcClient;

  public PropertyImportRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<MatchRow> findMatchCandidates(
      long officeId, Collection<String> normalizedAddresses, int perAddressLimit) {
    if (normalizedAddresses.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            SELECT ranked.id, ranked.address_key, ranked.address_detail_key
            FROM (
                SELECT p.id, wanted.address_key,
                       lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g'))
                           AS address_detail_key,
                       row_number() OVER (
                         PARTITION BY wanted.address_key COLLATE "C" ORDER BY p.id) AS rn
                FROM (SELECT DISTINCT unnest(CAST(:addresses AS text[])) AS address_key) wanted
                JOIN property p
                  ON p.office_id = :officeId AND p.deleted_at IS NULL
                 AND lower(regexp_replace(coalesce(p.address, ''), '\\s+', '', 'g'))
                     = wanted.address_key
            ) ranked
            WHERE ranked.rn <= :perAddressLimit
            ORDER BY ranked.id
            """)
        .param("officeId", officeId)
        .param("addresses", normalizedAddresses.toArray(String[]::new))
        .param("perAddressLimit", perAddressLimit)
        .query((rs, rowNum) -> new MatchRow(rs.getLong(1), rs.getString(2), rs.getString(3)))
        .list();
  }

  public List<AddressRow> findByAddress(
      long officeId, List<String> addresses, List<String> details) {
    return jdbcClient
        .sql(
            """
            SELECT wanted.address_key, wanted.detail_key, matched.id
              FROM unnest(CAST(:addresses AS text[]), CAST(:details AS text[]))
                   AS wanted(address_key, detail_key)
             CROSS JOIN LATERAL (
                SELECT p.id FROM property p
                 WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                   AND lower(regexp_replace(coalesce(p.address, ''), '\\s+', '', 'g'))
                       = wanted.address_key
                   AND (wanted.detail_key = ''
                        OR lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g'))
                           = wanted.detail_key)
                 LIMIT 2
             ) matched
            """)
        .param("officeId", officeId)
        .param("addresses", addresses.toArray(String[]::new))
        .param("details", details.toArray(String[]::new))
        .query((rs, rowNum) -> new AddressRow(rs.getString(1), rs.getString(2), rs.getLong(3)))
        .list();
  }

  public Long findDefaultCategoryId(long officeId) {
    return jdbcClient
        .sql(
            "SELECT c.id FROM property_category c WHERE (c.office_id IS NULL OR c.office_id ="
                + " :officeId) AND c.active ORDER BY c.is_system DESC, c.id LIMIT 1")
        .param("officeId", officeId)
        .query(Long.class)
        .optional()
        .orElse(null);
  }

  public ImportedRecordState inspect(long officeId, long propertyId, Long importedOfferId) {
    return jdbcClient
        .sql(
            "SELECT p.version, p.deleted_at IS NOT NULL, p.registration_stage <> 'DRAFT' AND NOT"
                + " EXISTS (SELECT 1 FROM entity_lifecycle_event e WHERE e.property_id = p.id AND"
                + " e.office_id = p.office_id AND e.creation_source = 'IMPORT' AND e.event_type ="
                + " 'CREATED'), EXISTS (SELECT 1 FROM contract WHERE property_id = p.id), EXISTS"
                + " (SELECT 1 FROM visit_candidate_property WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM property_access_approval WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM visit_property_apply_grant WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM visit_request WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM visit_contact_record WHERE office_id = p.office_id"
                + " AND property_id = p.id), EXISTS"
                + " (SELECT 1 FROM property_owner_occupant WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM customer_property_interest WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM demand_match_exclusion WHERE property_id = p.id) OR EXISTS"
                + " (SELECT 1 FROM property_offer WHERE property_id = p.id AND id IS DISTINCT FROM"
                + " CAST(:importedOfferId AS bigint)) OR EXISTS (SELECT 1"
                + " FROM property_field_value WHERE property_id = p.id) OR EXISTS (SELECT 1 FROM"
                + " property_photo WHERE property_id = p.id) OR EXISTS (SELECT 1 FROM task WHERE"
                + " related_property_id = p.id) OR EXISTS (SELECT 1 FROM customer_inquiry WHERE"
                + " property_id = p.id) OR EXISTS (SELECT 1 FROM quick_record WHERE property_id ="
                + " p.id) OR EXISTS (SELECT 1 FROM work_share WHERE"
                + " target_type = 'PROPERTY' AND target_id = p.id) OR EXISTS (SELECT 1 FROM"
                + " work_assignment_event WHERE target_type = 'PROPERTY' AND target_id = p.id AND"
                + " action IN ('SHARE', 'UNSHARE')) OR EXISTS (SELECT 1 FROM entity_lifecycle_event"
                + " WHERE property_id = p.id AND supersedes_event_id IS NOT NULL)"
                + " FROM property p WHERE p.id = :id"
                + " AND p.office_id ="
                + " :officeId FOR UPDATE OF p")
        .param("id", propertyId)
        .param("officeId", officeId)
        .param("importedOfferId", importedOfferId)
        .query(
            (rs, rowNum) -> {
              if (rs.getBoolean(4)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.LEGAL_RETENTION);
              }
              if (rs.getBoolean(5)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.EXTERNAL_LINK);
              }
              if (rs.getLong(1) > 1 || rs.getBoolean(2) || rs.getBoolean(3) || rs.getBoolean(6)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.FOLLOW_UP_EDIT);
              }
              return ImportedRecordState.removable();
            })
        .optional()
        .orElse(ImportedRecordState.missing());
  }
}
