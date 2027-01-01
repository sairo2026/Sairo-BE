package com.sairo.be.domain.migration.repository;

import com.sairo.be.global.support.PageQuery;
import java.util.List;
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

  private final JdbcClient jdbc;

  public ImportPropertyActivationRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record Counts(long active, long drafts) {}

  public record Row(
      long propertyId,
      long version,
      String name,
      String address,
      Long managingMembershipId,
      String registrationStage,
      String reason) {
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

  public List<Row> list(long office, long batch, PageQuery page) {
    return jdbc.sql(
            """
        SELECT p.id, p.version, p.name, p.address, p.managing_membership_id, p.registration_stage,
               CASE WHEN p.registration_stage = 'ACTIVE' THEN NULL
                    WHEN nullif(btrim(p.address), '') IS NULL THEN 'ADDRESS_REQUIRED'
                    WHEN NOT EXISTS (SELECT 1 FROM office_membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.office_id = p.office_id AND m.id = p.managing_membership_id
                          AND m.status = 'APPROVED' AND m.role IN ('OWNER','AGENT')
                          AND u.account_status = 'ACTIVE') THEN 'MANAGER_UNAVAILABLE'
                    WHEN EXISTS (SELECT FROM property_category c WHERE c.id = p.category_id
                        AND c.office_id IS NULL AND c.code = 'UNCLASSIFIED')
                        THEN 'CATEGORY_REQUIRED'
                    ELSE 'READY' END
        """
                + LINKED
                + " ORDER BY l.id LIMIT :size OFFSET :offset")
        .param("office", office)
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
                    rs.getString(7)))
        .list();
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
