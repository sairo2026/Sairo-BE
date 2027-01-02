package com.sairo.be.domain.migration.repository;

import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.WorkEditPolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ImportPropertyActivationRepository {

  private static final String LINKED =
      """
      FROM import_record_link l
      JOIN property p ON p.id = l.target_entity_id AND p.office_id = l.office_id
      WHERE l.office_id = :office AND l.batch_id = :batch
        AND l.source_type = 'PROPERTY' AND l.target_entity_type = 'PROPERTY'
        AND p.deleted_at IS NULL
      """;

  private static final String SHARES =
      """
      coalesce((SELECT string_agg(CAST(s.membership_id AS text), ',' ORDER BY s.membership_id)
                  FROM work_share s
                 WHERE s.office_id = l.office_id AND s.target_type = 'PROPERTY'
                   AND s.target_id = l.target_entity_id), '')
      """;

  private static final String LAST_EVENT =
      """
      coalesce((SELECT max(e.id) FROM entity_lifecycle_event e
                 WHERE e.property_id = l.target_entity_id), 0)
      """;

  private static final String UNTOUCHED =
      "coalesce(l.saved_values->'activation'->>'shares' = "
          + SHARES
          + " AND CAST(l.saved_values->'activation'->>'event' AS bigint) = "
          + LAST_EVENT
          + ", false)";

  private final JdbcClient jdbc;
  private final WorkEditPolicy editPolicy;

  public ImportPropertyActivationRepository(JdbcClient jdbc, WorkEditPolicy editPolicy) {
    this.jdbc = jdbc;
    this.editPolicy = editPolicy;
  }

  public record Counts(long active, long drafts) {}

  public record Row(
      long propertyId,
      long version,
      String name,
      String address,
      Long managingMembershipId,
      String registrationStage,
      String reason,
      boolean undoable,
      @Schema(
              nullable = true,
              description =
                  "MANAGER_NOT_FOUND, MANAGER_AMBIGUOUS, MANAGER_UNAVAILABLE. 담당자가 있으면 null")
          String managerIssue) {
    public Row notUndoable() {
      return new Row(
          propertyId,
          version,
          name,
          address,
          managingMembershipId,
          registrationStage,
          reason,
          false,
          managerIssue);
    }

    @Override
    public String toString() {
      return "Row[redacted]";
    }
  }

  public Counts counts(long office, long batch) {
    return jdbc.sql(
            """
            SELECT count(*) FILTER (WHERE p.registration_stage = 'ACTIVE'),
                   count(*) FILTER (WHERE p.registration_stage = 'DRAFT')
            """
                + LINKED)
        .param("office", office)
        .param("batch", batch)
        .query((rs, pos) -> new Counts(rs.getLong(1), rs.getLong(2)))
        .single();
  }

  public List<Row> list(
      long office, long member, long batch, boolean managerAvailable, PageQuery page) {
    return jdbc.sql(
            """
            SELECT p.id, p.version, p.name, p.address, p.managing_membership_id, p.registration_stage,
                   CASE WHEN p.registration_stage = 'ACTIVE' THEN NULL
                        WHEN NOT %1$s THEN 'MANAGER_UNAVAILABLE'
                        WHEN p.managing_membership_id IS NULL AND NOT :managerAvailable
                          THEN 'MANAGER_UNAVAILABLE'
                        WHEN nullif(btrim(p.address), '') IS NULL THEN 'ADDRESS_REQUIRED'
                        WHEN p.managing_membership_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM office_membership m JOIN app_user u ON u.id = m.user_id
                            WHERE m.office_id = p.office_id AND m.id = p.managing_membership_id
                              AND m.status = 'APPROVED' AND m.role IN ('OWNER','AGENT')
                              AND u.account_status = 'ACTIVE') THEN 'MANAGER_UNAVAILABLE'
                        ELSE 'READY' END,
                   p.registration_stage = 'ACTIVE'
                     AND coalesce(CAST(l.saved_values->'activation'->>'version' AS bigint) = p.version,
                                  false)
                     AND %2$s
                     AND %3$s,
                   CASE WHEN p.managing_membership_id IS NULL
                     THEN l.saved_values->>'managerIssue' END
            """
                    .formatted(
                        PropertyEditorSql.editable("true", "true"),
                        PropertyEditorSql.editableByAssigned(
                            ":assignedOnly AND NOT (l.saved_values->'activation'->'fields'"
                                + " @> CAST('[\"managingMembershipId\"]' AS jsonb))",
                            "true"),
                        UNTOUCHED)
                + LINKED
                + " ORDER BY l.id LIMIT :size OFFSET :offset")
        .param("office", office)
        .param("member", member)
        .param("assignedOnly", editPolicy.assignedOnly())
        .param("managerAvailable", managerAvailable)
        .param("batch", batch)
        .param("size", page.size())
        .param("offset", (long) page.page() * page.size())
        .query(
            (rs, pos) ->
                new Row(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getString(3),
                    rs.getString(4),
                    (Long) rs.getObject(5),
                    rs.getString(6),
                    rs.getString(7),
                    rs.getBoolean(8),
                    rs.getString(9)))
        .list();
  }

  public record Filled(
      long version, List<String> fields, String previousAddress, boolean untouched) {
    @Override
    public String toString() {
      return "Filled[redacted]";
    }
  }

  public void recordActivation(
      long office,
      long batch,
      long property,
      long version,
      List<String> fields,
      String previousAddress) {
    saveActivation("batch_id", batch, office, property, version, fields, previousAddress);
  }

  public void recordLinkedActivation(
      long office,
      long link,
      long property,
      long version,
      List<String> fields,
      String previousAddress) {
    saveActivation("id", link, office, property, version, fields, previousAddress);
  }

  private void saveActivation(
      String column,
      long value,
      long office,
      long property,
      long version,
      List<String> fields,
      String previousAddress) {
    jdbc.sql(
            """
            UPDATE import_record_link l
               SET saved_values = coalesce(saved_values, CAST('{}' AS jsonb)) || jsonb_build_object(
                     'activation', jsonb_strip_nulls(jsonb_build_object(
                       'version', CAST(:version AS bigint),
                       'fields', to_jsonb(string_to_array(:fields, ',')),
                       'address', CAST(:address AS text),
                       'shares', %s,
                       'event', %s)))
             WHERE office_id = :office AND source_type = 'PROPERTY'
               AND target_entity_type = 'PROPERTY' AND target_entity_id = :property
               AND\s\
            """
                    .formatted(SHARES, LAST_EVENT)
                + column
                + " = :value")
        .param("version", version)
        .param("fields", String.join(",", fields))
        .param("address", previousAddress)
        .param("office", office)
        .param("property", property)
        .param("value", value)
        .update();
  }

  public void clearActivation(long office, long batch, long property) {
    clear(" AND batch_id = :value", batch, office, property);
  }

  public void clearLinkedActivation(long office, long link, long property) {
    clear(" AND id = :value", link, office, property);
  }

  private void clear(String by, long value, long office, long property) {
    jdbc.sql(
            """
            UPDATE import_record_link
               SET saved_values = nullif(saved_values - 'activation', CAST('{}' AS jsonb))
             WHERE office_id = :office AND source_type = 'PROPERTY'
               AND target_entity_type = 'PROPERTY' AND target_entity_id = :property
            """
                + by)
        .param("office", office)
        .param("value", value)
        .param("property", property)
        .update();
  }

  public Optional<Filled> findActivation(long office, long batch, long property) {
    return filled(" AND l.batch_id = :value", batch, office, property);
  }

  public Optional<Filled> findLinkedActivation(long office, long link, long property) {
    return filled(" AND l.id = :value", link, office, property);
  }

  private Optional<Filled> filled(String by, long value, long office, long property) {
    return jdbc.sql(
            """
            SELECT CAST(l.saved_values->'activation'->>'version' AS bigint),
                   ARRAY(SELECT jsonb_array_elements_text(l.saved_values->'activation'->'fields')),
                   l.saved_values->'activation'->>'address',
                   %s
              FROM import_record_link l
             WHERE l.office_id = :office AND l.source_type = 'PROPERTY'
               AND l.target_entity_type = 'PROPERTY' AND l.target_entity_id = :property
               AND l.saved_values->'activation'->>'event' IS NOT NULL
            """
                    .formatted(UNTOUCHED)
                + by)
        .param("office", office)
        .param("value", value)
        .param("property", property)
        .query(
            (rs, pos) ->
                new Filled(
                    rs.getLong(1),
                    List.of((String[]) rs.getArray(2).getArray()),
                    rs.getString(3),
                    rs.getBoolean(4)))
        .optional();
  }

  public Set<Long> managerUnresolved(long office, long batch, List<Long> properties) {
    return Set.copyOf(
        jdbc.sql(
                """
                SELECT DISTINCT target_entity_id FROM import_record_link
                 WHERE office_id = :office AND batch_id = :batch AND source_type = 'PROPERTY'
                   AND target_entity_type = 'PROPERTY' AND target_entity_id IN (:properties)
                   AND saved_values->>'managerIssue' IS NOT NULL
                """)
            .param("office", office)
            .param("batch", batch)
            .param("properties", properties)
            .query(Long.class)
            .list());
  }

  public boolean contains(long office, long batch, long property) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 " + LINKED + " AND p.id = :property)")
        .param("office", office)
        .param("batch", batch)
        .param("property", property)
        .query(Boolean.class)
        .single();
  }
}
