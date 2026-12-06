package com.sairo.be.demo.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("demo")
@Repository
public class DemoWorkspaceRepository {

  private final JdbcClient jdbc;

  public DemoWorkspaceRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record VersionedRow(long id, long version) {}

  public record PhotoRow(String objectKey, String description, int sortOrder) {}

  public record PartyRow(long id, int sequenceNo) {}

  public PartyRow party(long contractId, boolean seller) {
    return jdbc.sql(
            "SELECT id, sequence_no FROM contract_party WHERE contract_id = :id AND side = :side"
                + " AND removed_at IS NULL ORDER BY sequence_no LIMIT 1")
        .param("id", contractId)
        .param("side", seller ? "SELLER_LANDLORD" : "BUYER_TENANT")
        .query((rs, row) -> new PartyRow(rs.getLong("id"), rs.getInt("sequence_no")))
        .single();
  }

  public boolean hasWorkspace(Collection<Long> officeIds) {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM customer WHERE office_id IN (:offices))")
        .param("offices", officeIds)
        .query(Boolean.class)
        .single();
  }

  public long systemCategoryId(String code) {
    return jdbc.sql(
            "SELECT id FROM property_category WHERE office_id IS NULL AND code = :code AND is_system")
        .param("code", code)
        .query(Long.class)
        .single();
  }

  public long latestRevisionId(long contractId) {
    return jdbc.sql(
            "SELECT id FROM contract_revision WHERE contract_id = :id"
                + " ORDER BY revision_no DESC LIMIT 1")
        .param("id", contractId)
        .query(Long.class)
        .single();
  }

  public long contractVersion(long contractId) {
    return jdbc.sql("SELECT version FROM contract WHERE id = :id")
        .param("id", contractId)
        .query(Long.class)
        .single();
  }

  public List<VersionedRow> overdueAutoTasks(long officeId, String sourceType, LocalDate before) {
    return jdbc.sql(
            "SELECT id, version FROM task WHERE office_id = :office AND source_type = :source"
                + " AND status = 'TODO' AND due_date < :before ORDER BY id")
        .param("office", officeId)
        .param("source", sourceType)
        .param("before", before)
        .query((rs, row) -> new VersionedRow(rs.getLong("id"), rs.getLong("version")))
        .list();
  }

  public List<PhotoRow> photos(Collection<Long> officeIds) {
    return jdbc.sql(
            "SELECT ph.object_key, ph.description, ph.sort_order FROM property_photo ph"
                + " JOIN property p ON p.id = ph.property_id WHERE p.office_id IN (:offices)")
        .param("offices", officeIds)
        .query(
            (rs, row) ->
                new PhotoRow(
                    rs.getString("object_key"),
                    rs.getString("description"),
                    rs.getInt("sort_order")))
        .list();
  }

  public void backdateCustomer(long customerId, Instant createdAt) {
    Timestamp at = Timestamp.from(createdAt);
    jdbc.sql("UPDATE customer SET created_at = :at, updated_at = :at WHERE id = :id")
        .param("at", at)
        .param("id", customerId)
        .update();
    jdbc.sql(
            "UPDATE entity_lifecycle_event SET effective_at = :at, recorded_at = :at"
                + " WHERE customer_id = :id AND event_type = 'CREATED'")
        .param("at", at)
        .param("id", customerId)
        .update();
    jdbc.sql("UPDATE customer_demand_condition SET created_at = :at WHERE customer_id = :id")
        .param("at", at)
        .param("id", customerId)
        .update();
  }

  public void backdateProperty(long propertyId, Instant createdAt) {
    Timestamp at = Timestamp.from(createdAt);
    jdbc.sql("UPDATE property SET created_at = :at, updated_at = :at WHERE id = :id")
        .param("at", at)
        .param("id", propertyId)
        .update();
    jdbc.sql(
            "UPDATE entity_lifecycle_event SET effective_at = :at, recorded_at = :at"
                + " WHERE property_id = :id AND event_type = 'CREATED'")
        .param("at", at)
        .param("id", propertyId)
        .update();
    jdbc.sql("UPDATE property_offer SET created_at = :at, updated_at = :at WHERE property_id = :id")
        .param("at", at)
        .param("id", propertyId)
        .update();
    jdbc.sql("UPDATE property_photo SET created_at = :at WHERE property_id = :id")
        .param("at", at)
        .param("id", propertyId)
        .update();
    jdbc.sql(
            "UPDATE property_owner_occupant SET created_at = :at, confirmed_at = :at"
                + " WHERE property_id = :id")
        .param("at", at)
        .param("id", propertyId)
        .update();
  }

  public void backdateConsultation(long consultationId) {
    jdbc.sql(
            "UPDATE customer_consultation SET created_at = occurred_at, updated_at = occurred_at"
                + " WHERE id = :id")
        .param("id", consultationId)
        .update();
  }

  public void backdateInterest(long customerId, long propertyId, Instant createdAt) {
    jdbc.sql(
            "UPDATE customer_property_interest SET created_at = :at"
                + " WHERE customer_id = :customer AND property_id = :property")
        .param("at", Timestamp.from(createdAt))
        .param("customer", customerId)
        .param("property", propertyId)
        .update();
  }

  public void backdateTask(long taskId, Instant createdAt) {
    jdbc.sql("UPDATE task SET created_at = :at WHERE id = :id")
        .param("at", Timestamp.from(createdAt))
        .param("id", taskId)
        .update();
  }

  public void backdateNotification(long notificationId, Instant createdAt, Instant readAt) {
    Timestamp at = Timestamp.from(createdAt);
    Timestamp read = Timestamp.from(readAt == null ? createdAt : readAt);
    jdbc.sql(
            "UPDATE notification SET created_at = :at, updated_at = :read,"
                + " read_at = CASE WHEN :unread THEN NULL ELSE CAST(:read AS timestamptz) END WHERE id = :id")
        .param("at", at)
        .param("read", read)
        .param("unread", readAt == null)
        .param("id", notificationId)
        .update();
  }
}
