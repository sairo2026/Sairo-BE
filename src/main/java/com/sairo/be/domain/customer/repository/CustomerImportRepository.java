package com.sairo.be.domain.customer.repository;

import com.sairo.be.global.support.ImportedRecordBlocker;
import com.sairo.be.global.support.ImportedRecordState;
import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CustomerImportRepository {

  private static final int MAX_OFFICE_PREVIEW_CUSTOMERS = 20_000;

  public record MatchRow(
      long customerId, String normalizedName, String phoneDigits, String secondaryPhoneDigits) {}

  public record ExistingMatchRow(
      long customerId,
      String normalizedName,
      String phoneDigits,
      String secondaryPhoneDigits,
      boolean archived) {}

  public record ContactKey(String normalizedName, String phoneDigits) {}

  private final JdbcClient jdbcClient;

  public CustomerImportRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean isSmallPreviewOffice(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT count(*) <= :maximum FROM (
              SELECT id FROM customer WHERE office_id = :officeId LIMIT :probe
            ) scoped
            """)
        .param("officeId", officeId)
        .param("maximum", MAX_OFFICE_PREVIEW_CUSTOMERS)
        .param("probe", MAX_OFFICE_PREVIEW_CUSTOMERS + 1)
        .query(Boolean.class)
        .single();
  }

  public List<MatchRow> findMatchCandidates(
      long officeId, Collection<String> normalizedNames, int perNameLimit) {
    return findMatchCandidates(officeId, normalizedNames, perNameLimit, false);
  }

  public List<MatchRow> findMatchCandidates(
      long officeId, Collection<String> normalizedNames, int perNameLimit, boolean scanOffice) {
    if (normalizedNames.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            scanOffice
                ? """
                WITH office_active AS MATERIALIZED (
                  SELECT c.id, c.phone, c.secondary_phone,
                         lower(regexp_replace(c.name, '\\s+', '', 'g')) AS name_key
                  FROM customer c
                  WHERE c.office_id = :officeId AND c.deleted_at IS NULL
                    AND NOT EXISTS (
                        SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id)
                ), ranked AS (
                  SELECT c.*, row_number() OVER (
                      PARTITION BY c.name_key COLLATE "C" ORDER BY c.id) AS position
                  FROM office_active c
                  JOIN (SELECT DISTINCT unnest(CAST(:names AS text[])) AS name_key) wanted
                    USING (name_key)
                )
                SELECT id, name_key, regexp_replace(coalesce(phone, ''), '\\D', '', 'g'),
                       regexp_replace(coalesce(secondary_phone, ''), '\\D', '', 'g')
                FROM ranked WHERE position <= :perNameLimit ORDER BY id
                """
                : """
                SELECT matched.id, wanted.name_key,
                       regexp_replace(coalesce(matched.phone, ''), '\\D', '', 'g'),
                       regexp_replace(coalesce(matched.secondary_phone, ''), '\\D', '', 'g')
                FROM (
                    SELECT DISTINCT unnest(CAST(:names AS text[])) AS name_key ORDER BY name_key
                ) wanted
                CROSS JOIN LATERAL (
                    SELECT c.id, c.phone, c.secondary_phone
                    FROM customer c
                    WHERE c.office_id = :officeId AND c.deleted_at IS NULL
                      AND lower(regexp_replace(c.name, '\\s+', '', 'g')) = wanted.name_key
                      AND NOT EXISTS (
                          SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id)
                    ORDER BY c.id
                    LIMIT :perNameLimit
                ) matched
                ORDER BY matched.id
                """)
        .param("officeId", officeId)
        .param("names", normalizedNames.toArray(String[]::new))
        .param("perNameLimit", perNameLimit)
        .query(
            (rs, rowNum) ->
                new MatchRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)))
        .list();
  }

  public List<ExistingMatchRow> findExistingMatches(
      long officeId, Collection<String> normalizedNames, Collection<ContactKey> contactKeys) {
    return findExistingMatches(officeId, normalizedNames, contactKeys, false);
  }

  public List<ExistingMatchRow> findExistingMatches(
      long officeId,
      Collection<String> normalizedNames,
      Collection<ContactKey> contactKeys,
      boolean scanOffice) {
    if (normalizedNames.isEmpty() || contactKeys.isEmpty()) {
      return List.of();
    }
    String[] keyNames = contactKeys.stream().map(ContactKey::normalizedName).toArray(String[]::new);
    String[] keyPhones = contactKeys.stream().map(ContactKey::phoneDigits).toArray(String[]::new);
    String matches =
        scanOffice
            ? """
            ), office_contacts AS MATERIALIZED (
                SELECT c.id, c.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM (
                    SELECT c.id, c.phone, c.secondary_phone, c.deleted_at,
                           lower(regexp_replace(c.name, '\\s+', '', 'g')) AS name_key
                    FROM customer c WHERE c.office_id = :officeId OFFSET 0
                ) c WHERE c.name_key IN (SELECT name_key FROM keys)
            ), matched AS MATERIALIZED (
                SELECT c.* FROM office_contacts c
                WHERE (c.name_key, c.phone_digits) IN (SELECT name_key, phone_digits FROM keys)
                   OR (c.name_key, c.secondary_digits) IN (SELECT name_key, phone_digits FROM keys)
            """
            : """
            ), hits AS MATERIALIZED (
                SELECT p.id, k.name_key
                FROM keys k JOIN customer p ON p.office_id = :officeId
                 AND lower(regexp_replace(p.name, '\\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(p.phone, ''), '\\D', '', 'g') = k.phone_digits
                UNION
                SELECT s.id, k.name_key
                FROM keys k JOIN customer s ON s.office_id = :officeId
                 AND lower(regexp_replace(s.name, '\\s+', '', 'g')) = k.name_key
                 AND regexp_replace(coalesce(s.secondary_phone, ''), '\\D', '', 'g') = k.phone_digits
            ), matched AS MATERIALIZED (
                SELECT c.id, h.name_key,
                       regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g') AS phone_digits,
                       regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '', 'g') AS secondary_digits,
                       c.deleted_at IS NOT NULL AS archived
                FROM hits h
                JOIN customer c ON c.id = h.id AND c.office_id = :officeId
            """;
    return jdbcClient
        .sql(
            """
            WITH RECURSIVE keys AS MATERIALIZED (
                SELECT name_key, phone_digits
                FROM unnest(CAST(:keyNames AS text[]), CAST(:keyPhones AS text[]))
                     AS k(name_key, phone_digits)
                JOIN (SELECT DISTINCT unnest(CAST(:names AS text[])) AS allowed_name) n
                  ON n.allowed_name = k.name_key
                GROUP BY name_key, phone_digits
            """
                + (scanOffice ? "" : " ORDER BY name_key COLLATE \"C\", phone_digits COLLATE \"C\"")
                + matches
                + """
                ), up(start_id, current_id) AS (
                    SELECT m.id, l.primary_customer_id
                    FROM matched m JOIN customer_merge_log l ON l.merged_customer_id = m.id
                    WHERE l.office_id = :officeId
                    UNION
                    SELECT up.start_id, l.primary_customer_id
                    FROM up JOIN customer_merge_log l ON l.merged_customer_id = up.current_id
                    WHERE l.office_id = :officeId
                ), roots AS (
                    SELECT up.start_id, r.id, r.deleted_at IS NOT NULL AS archived
                    FROM up JOIN customer r ON r.id = up.current_id AND r.office_id = :officeId
                    WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = r.id)
                )
                SELECT coalesce(r.id, m.id), m.name_key, m.phone_digits, m.secondary_digits,
                       coalesce(r.archived, m.archived)
                FROM matched m LEFT JOIN roots r ON r.start_id = m.id
                ORDER BY m.id
                """)
        .param("officeId", officeId)
        .param("names", normalizedNames.toArray(String[]::new))
        .param("keyNames", keyNames)
        .param("keyPhones", keyPhones)
        .query(
            (rs, rowNum) ->
                new ExistingMatchRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getBoolean(5)))
        .list();
  }

  public void deleteDemandConditions(long customerId) {
    jdbcClient
        .sql("DELETE FROM customer_demand_condition WHERE customer_id = :id")
        .param("id", customerId)
        .update();
  }

  public ImportedRecordState inspect(
      long officeId, long customerId, long importedVersion, List<Long> importedDemandIds) {
    return jdbcClient
        .sql(
            "SELECT c.version, c.deleted_at IS NOT NULL,"
                + " EXISTS (SELECT 1 FROM contract_party WHERE customer_id = c.id),"
                + " EXISTS (SELECT 1 FROM visit_coordination WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM guest_email_suppression WHERE office_id ="
                + " c.office_id AND customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM guest_email_delivery_feedback WHERE office_id ="
                + " c.office_id AND customer_id = c.id),"
                + " EXISTS (SELECT 1 FROM property_owner_occupant WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_property_interest WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_demand_condition WHERE customer_id = c.id"
                + " AND id <> ALL (:demands))"
                + " OR EXISTS (SELECT 1 FROM demand_match_exclusion x JOIN"
                + " customer_demand_condition d ON d.id = x.demand_condition_id"
                + " WHERE d.customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_consultation WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_merge_log WHERE primary_customer_id = c.id"
                + " OR merged_customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM task WHERE related_customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM work_share WHERE target_type = 'CUSTOMER'"
                + " AND target_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM work_assignment_event WHERE target_type = 'CUSTOMER'"
                + " AND target_id = c.id AND action IN ('SHARE', 'UNSHARE'))"
                + " OR EXISTS (SELECT 1 FROM entity_lifecycle_event WHERE customer_id = c.id"
                + " AND supersedes_event_id IS NOT NULL)"
                + " OR EXISTS (SELECT 1 FROM customer_inquiry WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_contact_hours WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_visit_preference WHERE office_id ="
                + " c.office_id AND customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM quick_record WHERE customer_id = c.id)"
                + " FROM customer c WHERE c.id = :id AND c.office_id = :officeId")
        .param("id", customerId)
        .param("officeId", officeId)
        .param("demands", importedDemandIds.toArray(Long[]::new))
        .query(
            (rs, rowNum) -> {
              if (rs.getBoolean(3)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.LEGAL_RETENTION);
              }
              if (rs.getBoolean(4)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.EXTERNAL_LINK);
              }
              if (rs.getLong(1) > importedVersion || rs.getBoolean(2) || rs.getBoolean(5)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.FOLLOW_UP_EDIT);
              }
              return ImportedRecordState.removable();
            })
        .optional()
        .orElse(ImportedRecordState.missing());
  }
}
