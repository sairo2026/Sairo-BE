package com.sairo.be.domain.task.repository;

import com.sairo.be.global.security.scope.RecordScopeSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class QuickRecordRepository {

  public record DefaultsRow(
      String dataSource,
      String processingBasis,
      String dataPurpose,
      int retentionMonths,
      Instant updatedAt,
      long version) {}

  public record CustomerRef(long customerId, String name) {}

  public record SavedCustomer(
      String name,
      String phone,
      String dataSource,
      String processingBasis,
      String dataPurpose,
      LocalDate retentionUntil,
      Instant createdAt,
      long version) {

    @Override
    public String toString() {
      return "SavedCustomer[redacted]";
    }
  }

  public record SavedProperty(
      String name,
      long categoryId,
      boolean unclassified,
      String registrationStage,
      Instant createdAt,
      long version) {}

  public record PendingRow(
      long id,
      Long customerId,
      Long propertyId,
      String name,
      boolean phoneMissing,
      boolean addressMissing,
      boolean unclassified,
      long createdBy,
      Instant createdAt) {}

  private final JdbcClient jdbcClient;

  public QuickRecordRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<DefaultsRow> defaults(long officeId) {
    return jdbcClient
        .sql(
            "SELECT data_source, processing_basis, data_purpose, retention_months, updated_at,"
                + " version FROM office_customer_intake_default WHERE office_id = :office")
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new DefaultsRow(
                    rs.getString("data_source"),
                    rs.getString("processing_basis"),
                    rs.getString("data_purpose"),
                    rs.getInt("retention_months"),
                    rs.getTimestamp("updated_at").toInstant(),
                    rs.getLong("version")))
        .optional();
  }

  public boolean insertDefaults(long officeId, DefaultsRow values, long membershipId, Instant now) {
    return jdbcClient
            .sql(
                "INSERT INTO office_customer_intake_default (office_id, data_source,"
                    + " processing_basis, data_purpose, retention_months,"
                    + " updated_by_membership_id, updated_at) VALUES (:office, :source, :basis,"
                    + " :purpose, :months, :member, :now) ON CONFLICT (office_id) DO NOTHING")
            .params(defaultsParams(officeId, values, membershipId, now))
            .update()
        == 1;
  }

  public boolean updateDefaults(
      long officeId, DefaultsRow values, long expectedVersion, long membershipId, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE office_customer_intake_default SET data_source = :source, processing_basis"
                    + " = :basis, data_purpose = :purpose, retention_months = :months,"
                    + " updated_by_membership_id = :member, updated_at = :now, version = version"
                    + " + 1 WHERE office_id = :office AND version = :version")
            .params(defaultsParams(officeId, values, membershipId, now))
            .param("version", expectedVersion)
            .update()
        == 1;
  }

  private static Map<String, Object> defaultsParams(
      long officeId, DefaultsRow values, long membershipId, Instant now) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    params.put("source", values.dataSource());
    params.put("basis", values.processingBasis());
    params.put("purpose", values.dataPurpose());
    params.put("months", values.retentionMonths());
    params.put("member", membershipId);
    params.put("now", Timestamp.from(now));
    return params;
  }

  public void insert(long officeId, Long customerId, Long propertyId, long member, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO quick_record (office_id, customer_id, property_id,"
                + " created_by_membership_id, created_at) VALUES (:office, :customer, :property,"
                + " :member, :now)")
        .param("office", officeId)
        .param("customer", customerId)
        .param("property", propertyId)
        .param("member", member)
        .param("now", Timestamp.from(now))
        .update();
  }

  public Optional<SavedCustomer> customer(long officeId, long customerId) {
    return jdbcClient
        .sql(
            "SELECT name, phone, data_source, processing_basis, data_purpose, retention_until,"
                + " created_at, version FROM customer WHERE id = :id AND office_id = :office")
        .param("id", customerId)
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new SavedCustomer(
                    rs.getString("name"),
                    rs.getString("phone"),
                    rs.getString("data_source"),
                    rs.getString("processing_basis"),
                    rs.getString("data_purpose"),
                    rs.getObject("retention_until", LocalDate.class),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getLong("version")))
        .optional();
  }

  public Optional<SavedProperty> property(long officeId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT p.name, p.category_id, c.code = 'UNCLASSIFIED' AS unclassified,"
                + " p.registration_stage, p.created_at, p.version FROM property p JOIN"
                + " property_category c ON c.id = p.category_id WHERE p.id = :id AND p.office_id ="
                + " :office")
        .param("id", propertyId)
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new SavedProperty(
                    rs.getString("name"),
                    rs.getLong("category_id"),
                    rs.getBoolean("unclassified"),
                    rs.getString("registration_stage"),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getLong("version")))
        .optional();
  }

  public List<CustomerRef> samePhone(long officeId, String digits, long excludeId, int limit) {
    return jdbcClient
        .sql(
            """
            WITH hits AS MATERIALIZED (
                SELECT c.id, c.name, c.updated_at FROM customer c
                WHERE c.office_id = :office AND c.deleted_at IS NULL AND c.id <> :exclude
                  AND (regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g') = :digits
                       OR regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '', 'g') = :digits)
                  AND NOT EXISTS (SELECT 1 FROM customer_merge_log l
                                  WHERE l.merged_customer_id = c.id)
            )
            SELECT id, name FROM hits ORDER BY updated_at DESC, id DESC LIMIT :limit
            """)
        .param("office", officeId)
        .param("exclude", excludeId)
        .param("digits", digits)
        .param("limit", limit)
        .query((rs, rowNum) -> new CustomerRef(rs.getLong(1), rs.getString(2)))
        .list();
  }

  public List<PendingRow> pending(
      long officeId, Long createdBy, Instant since, Long beforeId, int limit, Long visibleTo) {
    Map<String, Object> params = new HashMap<>();
    if (visibleTo != null) {
      RecordScopeSql.bind(params, officeId, visibleTo);
    }
    params.put("office", officeId);
    params.put("since", Timestamp.from(since));
    params.put("limit", limit);
    if (createdBy != null) {
      params.put("member", createdBy);
    }
    if (beforeId != null) {
      params.put("before", beforeId);
    }
    return jdbcClient
        .sql(
            "SELECT q.id, q.customer_id, q.property_id, coalesce(c.name, p.name) AS name,"
                + " coalesce(c.phone, '') = '' AS phone_missing, coalesce(p.address, '') = '' AS"
                + " address_missing, coalesce(pc.code = 'UNCLASSIFIED', false) AS unclassified,"
                + " q.created_by_membership_id, q.created_at FROM quick_record q LEFT JOIN customer"
                + " c ON c.id = q.customer_id LEFT JOIN property p ON p.id = q.property_id LEFT"
                + " JOIN property_category pc ON pc.id = p.category_id WHERE q.office_id = :office"
                + " AND q.completed_at IS NULL AND q.created_at >= :since"
                + (createdBy == null ? "" : " AND q.created_by_membership_id = :member")
                + (beforeId == null ? "" : " AND q.id < :before")
                + (visibleTo == null
                    ? ""
                    : " AND (q.customer_id IN "
                        + RecordScopeSql.visibleCustomers()
                        + " OR q.property_id IN "
                        + RecordScopeSql.visibleProperties()
                        + ")")
                + " AND ((c.id IS NOT NULL AND c.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM"
                + " customer_merge_log l WHERE l.merged_customer_id = c.id)) OR (p.id IS NOT NULL"
                + " AND p.deleted_at IS NULL AND p.registration_stage = 'DRAFT'))"
                + " ORDER BY q.id DESC LIMIT :limit")
        .params(params)
        .query(
            (rs, rowNum) ->
                new PendingRow(
                    rs.getLong("id"),
                    rs.getObject("customer_id", Long.class),
                    rs.getObject("property_id", Long.class),
                    rs.getString("name"),
                    rs.getBoolean("phone_missing"),
                    rs.getBoolean("address_missing"),
                    rs.getBoolean("unclassified"),
                    rs.getLong("created_by_membership_id"),
                    rs.getTimestamp("created_at").toInstant()))
        .list();
  }

  public boolean complete(long officeId, long id, long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE quick_record SET completed_at = :now, completed_by_membership_id = :member"
                + " WHERE id = :id AND office_id = :office AND completed_at IS NULL")
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .param("id", id)
        .param("office", officeId)
        .update();
    return jdbcClient
        .sql("SELECT EXISTS (SELECT 1 FROM quick_record WHERE id = :id AND office_id = :office)")
        .param("id", id)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }
}
