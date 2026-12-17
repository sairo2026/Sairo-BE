package com.sairo.be.domain.customer.repository;

import com.sairo.be.global.support.ImportedRecordBlocker;
import com.sairo.be.global.support.ImportedRecordState;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CustomerImportRepository {

  public record MatchRow(
      long customerId, String normalizedName, String phoneDigits, String secondaryPhoneDigits) {}

  public record ExistingMatchRow(
      long customerId,
      String normalizedName,
      String phoneDigits,
      String secondaryPhoneDigits,
      boolean archived) {}

  public record ContactKey(String normalizedName, String phoneDigits) {}

  private record NamedRow(long id, String name, String phone, String secondary, boolean archived) {}

  private record MergeRoot(long startId, long rootId, boolean archived) {}

  private final JdbcClient jdbcClient;

  public CustomerImportRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<MatchRow> findMatchCandidates(
      long officeId, Collection<String> normalizedNames, int perNameLimit) {
    if (normalizedNames.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            SELECT matched.id, wanted.name_key,
                   regexp_replace(coalesce(matched.phone, ''), '\\D', '', 'g'),
                   regexp_replace(coalesce(matched.secondary_phone, ''), '\\D', '', 'g')
            FROM (SELECT DISTINCT unnest(CAST(:names AS text[])) AS name_key) wanted
            CROSS JOIN LATERAL (
                SELECT c.id, c.phone, c.secondary_phone
                FROM customer c
                WHERE c.office_id = :officeId AND c.deleted_at IS NULL
                  AND lower(regexp_replace(c.name, '\\s+', '', 'g')) = wanted.name_key
                  AND NOT EXISTS (
                      SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id)
                ORDER BY c.id + 0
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
    if (normalizedNames.isEmpty() || contactKeys.isEmpty()) {
      return List.of();
    }
    String[] keyNames = contactKeys.stream().map(ContactKey::normalizedName).toArray(String[]::new);
    String[] keyPhones = contactKeys.stream().map(ContactKey::phoneDigits).toArray(String[]::new);
    List<NamedRow> rows =
        jdbcClient
            .sql(
                "WITH k AS MATERIALIZED (SELECT DISTINCT name_key, phone_digits FROM"
                    + " unnest(CAST(:keyNames AS text[]), CAST(:keyPhones AS text[])) AS k(name_key,"
                    + " phone_digits)), hit AS MATERIALIZED (SELECT p.id FROM k JOIN customer p ON"
                    + " p.office_id = :officeId AND lower(regexp_replace(p.name, '\\s+', '', 'g')) ="
                    + " k.name_key AND regexp_replace(coalesce(p.phone, ''), '\\D', '', 'g') ="
                    + " k.phone_digits UNION SELECT s.id FROM k JOIN customer s ON s.office_id ="
                    + " :officeId AND lower(regexp_replace(s.name, '\\s+', '', 'g')) = k.name_key AND"
                    + " regexp_replace(coalesce(s.secondary_phone, ''), '\\D', '', 'g') ="
                    + " k.phone_digits) SELECT c.id, lower(regexp_replace(c.name, '\\s+', '', 'g')),"
                    + " regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g'),"
                    + " regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '', 'g'),"
                    + " c.deleted_at IS NOT NULL FROM hit JOIN customer c ON c.id = hit.id WHERE"
                    + " c.office_id = :officeId AND lower(regexp_replace(c.name, '\\s+', '', 'g')) IN"
                    + " (:names) ORDER BY c.id")
            .param("officeId", officeId)
            .param("names", normalizedNames)
            .param("keyNames", keyNames)
            .param("keyPhones", keyPhones)
            .query(
                (rs, rowNum) ->
                    new NamedRow(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getBoolean(5)))
            .list();
    if (rows.isEmpty()) {
      return List.of();
    }
    Map<Long, MergeRoot> rootOf = new HashMap<>();
    for (MergeRoot root :
        jdbcClient
            .sql(
                "WITH RECURSIVE up(start_id, current_id) AS (SELECT l.merged_customer_id,"
                    + " l.primary_customer_id FROM customer_merge_log l JOIN customer p ON p.id ="
                    + " l.primary_customer_id AND p.office_id = :officeId WHERE"
                    + " l.merged_customer_id IN (:ids) UNION SELECT up.start_id,"
                    + " l.primary_customer_id FROM up JOIN customer_merge_log l ON"
                    + " l.merged_customer_id = up.current_id JOIN customer p ON p.id ="
                    + " l.primary_customer_id AND p.office_id = :officeId) SELECT up.start_id,"
                    + " up.current_id, r.deleted_at IS NOT NULL FROM up JOIN customer r ON r.id ="
                    + " up.current_id AND r.office_id = :officeId"
                    + " WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE"
                    + " p.merged_customer_id = up.current_id)")
            .param("ids", rows.stream().map(NamedRow::id).toList())
            .param("officeId", officeId)
            .query((rs, rowNum) -> new MergeRoot(rs.getLong(1), rs.getLong(2), rs.getBoolean(3)))
            .list()) {
      rootOf.put(root.startId(), root);
    }
    return rows.stream()
        .map(
            row -> {
              MergeRoot root = rootOf.get(row.id());
              return new ExistingMatchRow(
                  root == null ? row.id() : root.rootId(),
                  row.name(),
                  row.phone(),
                  row.secondary(),
                  root == null ? row.archived() : root.archived());
            })
        .toList();
  }

  public ImportedRecordState inspect(long officeId, long customerId) {
    return jdbcClient
        .sql(
            "SELECT c.version, c.deleted_at IS NOT NULL,"
                + " EXISTS (SELECT 1 FROM contract_party WHERE customer_id = c.id),"
                + " EXISTS (SELECT 1 FROM visit_coordination WHERE customer_id = c.id),"
                + " EXISTS (SELECT 1 FROM property_owner_occupant WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_property_interest WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_demand_condition WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_consultation WHERE customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM customer_merge_log WHERE primary_customer_id = c.id"
                + " OR merged_customer_id = c.id)"
                + " OR EXISTS (SELECT 1 FROM task WHERE related_customer_id = c.id)"
                + " FROM customer c WHERE c.id = :id AND c.office_id = :officeId")
        .param("id", customerId)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) -> {
              if (rs.getBoolean(3)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.LEGAL_RETENTION);
              }
              if (rs.getBoolean(4)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.EXTERNAL_LINK);
              }
              if (rs.getLong(1) > 1 || rs.getBoolean(2) || rs.getBoolean(5)) {
                return ImportedRecordState.blockedBy(ImportedRecordBlocker.FOLLOW_UP_EDIT);
              }
              return ImportedRecordState.removable();
            })
        .optional()
        .orElse(ImportedRecordState.missing());
  }
}
