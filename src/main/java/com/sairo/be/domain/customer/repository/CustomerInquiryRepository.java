package com.sairo.be.domain.customer.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CustomerInquiryRepository {

  public record Values(
      String title,
      Long demandConditionId,
      Long propertyId,
      String status,
      String statusNote,
      String visitMethod) {

    @Override
    public String toString() {
      return "Values[" + status + "]";
    }
  }

  public record InquiryRow(
      long id,
      long customerId,
      String role,
      Values values,
      String dealType,
      String propertyName,
      Instant statusChangedAt,
      Instant createdAt,
      Instant updatedAt,
      long version) {}

  public record Cursor(Instant at, long id) {}

  public record EventRow(String from, String to, long actor, Instant at) {}

  public record HoursRow(
      long customerId, String windows, String note, Instant updatedAt, long version) {}

  private static final String SELECT =
      "SELECT i.id, i.customer_id, i.role, i.title, d.id AS demand_condition_id, i.property_id,"
          + " i.status, i.status_note, i.visit_method, i.status_changed_at, i.created_at,"
          + " i.updated_at, i.version, d.deal_type, p.name AS property_name FROM customer_inquiry i"
          + " LEFT JOIN customer_demand_condition d ON d.id = i.demand_condition_id"
          + " AND d.deleted_at IS NULL LEFT JOIN property p ON p.id = i.property_id"
          + " AND p.office_id = i.office_id";

  private final JdbcClient jdbcClient;

  public CustomerInquiryRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<InquiryRow> list(
      long officeId, Collection<Long> customerIds, Cursor after, int limit) {
    Map<String, Object> params = new HashMap<>();
    if (after != null) {
      params.put("afterAt", Timestamp.from(after.at()));
      params.put("afterId", after.id());
    }
    return jdbcClient
        .sql(
            SELECT
                + " WHERE i.office_id = :office AND i.customer_id IN (:customers)"
                + (after == null ? "" : " AND (i.updated_at, i.id) < (:afterAt, :afterId)")
                + " ORDER BY i.updated_at DESC, i.id DESC LIMIT :limit")
        .params(params)
        .param("office", officeId)
        .param("customers", customerIds)
        .param("limit", limit)
        .query((rs, rowNum) -> row(rs))
        .list();
  }

  public Optional<InquiryRow> find(long officeId, long inquiryId) {
    return jdbcClient
        .sql(SELECT + " WHERE i.id = :id AND i.office_id = :office")
        .param("id", inquiryId)
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public int count(long officeId, Collection<Long> customerIds) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM customer_inquiry WHERE office_id = :office AND customer_id IN"
                + " (:customers)")
        .param("office", officeId)
        .param("customers", customerIds)
        .query(Integer.class)
        .single();
  }

  public long insert(
      long officeId, long customerId, String role, Values values, long actor, Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO customer_inquiry (office_id, customer_id, role, title,"
                + " demand_condition_id, property_id, status, status_note, visit_method,"
                + " status_changed_at,"
                + " created_by_membership_id, created_at, updated_at) VALUES (:office, :customer,"
                + " :role, :title, :condition, :property, :status, :note, :visitMethod, :now,"
                + " :actor, :now, :now)"
                + " RETURNING id")
        .params(params(values))
        .param("office", officeId)
        .param("customer", customerId)
        .param("role", role)
        .param("actor", actor)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public boolean update(
      long inquiryId, Values values, long expectedVersion, long actor, Instant now) {
    return jdbcClient
            .sql(
                "WITH old AS (SELECT id, status FROM customer_inquiry WHERE id = :id AND version ="
                    + " :version FOR UPDATE), changed AS (UPDATE customer_inquiry i SET title ="
                    + " :title, demand_condition_id = :condition, property_id = :property, status ="
                    + " :status, status_note = :note, visit_method = :visitMethod,"
                    + " status_changed_at = CASE WHEN old.status <>"
                    + " :status THEN :now ELSE i.status_changed_at END, updated_at = :now, version"
                    + " = i.version + 1 FROM old WHERE i.id = old.id RETURNING i.id, old.status AS"
                    + " previous), logged AS (INSERT INTO customer_inquiry_event (inquiry_id,"
                    + " from_status, to_status, actor_membership_id, created_at) SELECT id,"
                    + " previous, :status, :actor, :now FROM changed WHERE previous <> :status)"
                    + " SELECT count(*) FROM changed")
            .params(params(values))
            .param("id", inquiryId)
            .param("version", expectedVersion)
            .param("actor", actor)
            .param("now", Timestamp.from(now))
            .query(Integer.class)
            .single()
        == 1;
  }

  private static Map<String, Object> params(Values values) {
    Map<String, Object> params = new HashMap<>();
    params.put("title", values.title());
    params.put("condition", values.demandConditionId());
    params.put("property", values.propertyId());
    params.put("status", values.status());
    params.put("note", values.statusNote());
    params.put("visitMethod", values.visitMethod());
    return params;
  }

  public List<EventRow> events(long inquiryId, int limit) {
    return jdbcClient
        .sql(
            "SELECT from_status, to_status, actor_membership_id, created_at FROM"
                + " customer_inquiry_event WHERE inquiry_id = :id ORDER BY id DESC LIMIT :limit")
        .param("id", inquiryId)
        .param("limit", limit)
        .query(
            (rs, rowNum) ->
                new EventRow(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getLong(3),
                    rs.getTimestamp(4).toInstant()))
        .list();
  }

  public boolean ownsCondition(Collection<Long> customerIds, long conditionId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM customer_demand_condition WHERE id = :id AND customer_id"
                + " IN (:customers) AND deleted_at IS NULL)")
        .param("id", conditionId)
        .param("customers", customerIds)
        .query(Boolean.class)
        .single();
  }

  public boolean isActiveProperty(long officeId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM property WHERE id = :id AND office_id = :office AND"
                + " deleted_at IS NULL)")
        .param("id", propertyId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public List<HoursRow> hours(long officeId, Collection<Long> customerIds, int limit) {
    return jdbcClient
        .sql(
            "SELECT windows::text, note, updated_at, version, customer_id FROM"
                + " customer_contact_hours WHERE customer_id IN (:customers) AND office_id ="
                + " :office ORDER BY updated_at DESC, customer_id DESC LIMIT :limit")
        .param("customers", customerIds)
        .param("office", officeId)
        .param("limit", limit)
        .query(
            (rs, rowNum) ->
                new HoursRow(
                    rs.getLong(5),
                    rs.getString(1),
                    rs.getString(2),
                    rs.getTimestamp(3).toInstant(),
                    rs.getLong(4)))
        .list();
  }

  public void saveHours(long officeId, long customerId, String windows, String note, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO customer_contact_hours (customer_id, office_id, windows, note, updated_at)"
                + " VALUES (:customer, :office, CAST(:windows AS jsonb), :note, :now) ON CONFLICT"
                + " (customer_id) DO UPDATE SET windows = excluded.windows, note = excluded.note,"
                + " updated_at = excluded.updated_at, version = customer_contact_hours.version + 1")
        .param("customer", customerId)
        .param("office", officeId)
        .param("windows", windows)
        .param("note", note)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void followMergedQuickRecord(
      long officeId, long primaryId, long mergedId, long actor, Instant now) {
    int moved =
        jdbcClient
            .sql(
                "UPDATE quick_record SET customer_id = :primary WHERE customer_id = :merged AND"
                    + " office_id = :office AND completed_at IS NULL AND NOT EXISTS (SELECT 1 FROM"
                    + " quick_record o WHERE o.customer_id = :primary)")
            .param("primary", primaryId)
            .param("merged", mergedId)
            .param("office", officeId)
            .update();
    if (moved == 0) {
      jdbcClient
          .sql(
              "UPDATE quick_record SET completed_at = :now, completed_by_membership_id = :actor"
                  + " WHERE customer_id = :merged AND office_id = :office AND completed_at IS"
                  + " NULL")
          .param("now", Timestamp.from(now))
          .param("actor", actor)
          .param("merged", mergedId)
          .param("office", officeId)
          .update();
    }
  }

  private static InquiryRow row(ResultSet rs) throws SQLException {
    return new InquiryRow(
        rs.getLong("id"),
        rs.getLong("customer_id"),
        rs.getString("role"),
        new Values(
            rs.getString("title"),
            rs.getObject("demand_condition_id", Long.class),
            rs.getObject("property_id", Long.class),
            rs.getString("status"),
            rs.getString("status_note"),
            rs.getString("visit_method")),
        rs.getString("deal_type"),
        rs.getString("property_name"),
        rs.getTimestamp("status_changed_at").toInstant(),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant(),
        rs.getLong("version"));
  }
}
