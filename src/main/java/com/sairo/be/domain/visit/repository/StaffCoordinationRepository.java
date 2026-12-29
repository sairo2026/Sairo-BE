package com.sairo.be.domain.visit.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class StaffCoordinationRepository {

  public record AvailabilityRow(
      Long id,
      String contactMethod,
      Instant heardAt,
      Long recordedByMembershipId,
      Instant recordedAt) {}

  public record SlotRow(Instant startsAt, Instant endsAt) {}

  public record ConfirmationRow(
      Long scheduleItemId,
      Long candidatePropertyId,
      String recordKind,
      String approverConsentMethod,
      Instant approverConsentedAt,
      String customerConsentMethod,
      Instant customerConsentedAt,
      boolean outsideApprovedTime,
      Long recordedByMembershipId) {}

  public record ConfirmationInsert(
      Long officeId,
      Long coordinationId,
      Long propertyId,
      Long requestId,
      String recordKind,
      Instant startsAt,
      String approverConsentMethod,
      Instant approverConsentedAt,
      String customerConsentMethod,
      Instant customerConsentedAt,
      Set<String> overriddenRules,
      String memo,
      Long recordedByMembershipId,
      Instant recordedAt) {}

  private final JdbcClient jdbcClient;

  public StaffCoordinationRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void insertAvailability(
      Long officeId,
      Long coordinationId,
      String contactMethod,
      Instant heardAt,
      Long membershipId,
      Instant now,
      List<SlotRow> slots) {
    Long id =
        jdbcClient
            .sql(
                "INSERT INTO visit_staff_availability (office_id, coordination_id, contact_method,"
                    + " heard_at, recorded_by_membership_id, recorded_at) VALUES (:office,"
                    + " :coordination, :method, :heardAt, :member, :now) RETURNING id")
            .param("office", officeId)
            .param("coordination", coordinationId)
            .param("method", contactMethod)
            .param("heardAt", Timestamp.from(heardAt))
            .param("member", membershipId)
            .param("now", Timestamp.from(now))
            .query(Long.class)
            .single();
    jdbcClient
        .sql(
            "INSERT INTO visit_staff_availability_slot (availability_id, starts_at, ends_at) SELECT"
                + " :id, s.starts_at, s.ends_at FROM unnest(CAST(string_to_array(:starts, ',') AS"
                + " timestamptz[]), CAST(string_to_array(:ends, ',') AS timestamptz[])) AS"
                + " s(starts_at, ends_at)")
        .param("id", id)
        .param(
            "starts",
            slots.stream().map(slot -> slot.startsAt().toString()).collect(Collectors.joining(",")))
        .param(
            "ends",
            slots.stream().map(slot -> slot.endsAt().toString()).collect(Collectors.joining(",")))
        .update();
  }

  public Optional<AvailabilityRow> latestAvailability(Long coordinationId) {
    return jdbcClient
        .sql(
            "SELECT id, contact_method, heard_at, recorded_by_membership_id, recorded_at FROM"
                + " visit_staff_availability WHERE coordination_id = :coordination ORDER BY"
                + " heard_at DESC, id DESC LIMIT 1")
        .param("coordination", coordinationId)
        .query(
            (rs, rowNum) ->
                new AvailabilityRow(
                    rs.getLong("id"),
                    rs.getString("contact_method"),
                    rs.getTimestamp("heard_at").toInstant(),
                    rs.getLong("recorded_by_membership_id"),
                    rs.getTimestamp("recorded_at").toInstant()))
        .optional();
  }

  public List<SlotRow> slotsOf(Long availabilityId) {
    return jdbcClient
        .sql(
            "SELECT starts_at, ends_at FROM visit_staff_availability_slot WHERE availability_id ="
                + " :id ORDER BY starts_at, id")
        .param("id", availabilityId)
        .query(
            (rs, rowNum) ->
                new SlotRow(
                    rs.getTimestamp("starts_at").toInstant(),
                    rs.getTimestamp("ends_at").toInstant()))
        .list();
  }

  public List<Long> companionsOf(Long coordinationId) {
    return jdbcClient
        .sql(
            "SELECT customer_id FROM visit_coordination_companion WHERE coordination_id ="
                + " :coordination ORDER BY added_at, customer_id")
        .param("coordination", coordinationId)
        .query(Long.class)
        .list();
  }

  public void addCompanion(
      Long officeId, Long coordinationId, Long customerId, Long membershipId, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO visit_coordination_companion (coordination_id, office_id, customer_id,"
                + " added_by_membership_id, added_at) VALUES (:coordination, :office, :customer,"
                + " :member, :now)")
        .param("coordination", coordinationId)
        .param("office", officeId)
        .param("customer", customerId)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public int removeCompanion(Long officeId, Long coordinationId, Long customerId) {
    return jdbcClient
        .sql(
            "DELETE FROM visit_coordination_companion WHERE coordination_id = :coordination AND"
                + " office_id = :office AND customer_id = :customer")
        .param("coordination", coordinationId)
        .param("office", officeId)
        .param("customer", customerId)
        .update();
  }

  public void recordEvent(
      Long officeId,
      Long coordinationId,
      String eventType,
      Long candidatePropertyId,
      String reasonCode,
      Long membershipId,
      Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO visit_coordination_staff_event (office_id, coordination_id, event_type,"
                + " candidate_property_id, reason_code, actor_membership_id, created_at) VALUES"
                + " (:office, :coordination, :type, :candidate, :reason, :member, :now)")
        .param("office", officeId)
        .param("coordination", coordinationId)
        .param("type", eventType)
        .param("candidate", candidatePropertyId)
        .param("reason", reasonCode)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void insertConfirmation(ConfirmationInsert row) {
    jdbcClient
        .sql(
            "INSERT INTO visit_contact_record (office_id, coordination_id, property_id,"
                + " visit_request_id, record_kind, contact_party, contact_method, visit_starts_at,"
                + " outside_approved_time, approver_consent_method, approver_consented_at,"
                + " customer_consent_method, customer_consented_at, overridden_rules, memo,"
                + " recorded_by_membership_id, recorded_at) VALUES (:office, :coordination,"
                + " :property, :request, :kind, :party, :method, :startsAt, :outside, :method,"
                + " :consentedAt, :customerMethod, :customerConsentedAt, :rules, :memo, :member,"
                + " :now)")
        .param("office", row.officeId())
        .param("coordination", row.coordinationId())
        .param("property", row.propertyId())
        .param("request", row.requestId())
        .param("kind", row.recordKind())
        .param("party", row.customerConsentMethod() == null ? "APPROVER" : "BOTH")
        .param("method", row.approverConsentMethod())
        .param("startsAt", Timestamp.from(row.startsAt()))
        .param("outside", !row.overriddenRules().isEmpty())
        .param("consentedAt", Timestamp.from(row.approverConsentedAt()))
        .param("customerMethod", row.customerConsentMethod())
        .param(
            "customerConsentedAt",
            row.customerConsentedAt() == null ? null : Timestamp.from(row.customerConsentedAt()))
        .param(
            "rules",
            row.overriddenRules().isEmpty() ? null : String.join(",", row.overriddenRules()))
        .param("memo", row.memo())
        .param("member", row.recordedByMembershipId())
        .param("now", Timestamp.from(row.recordedAt()))
        .update();
  }

  public List<ConfirmationRow> confirmationsOf(Long officeId, Long coordinationId) {
    return jdbcClient
        .sql(
            "SELECT si.id, si.candidate_property_id, r.record_kind, r.approver_consent_method,"
                + " r.approver_consented_at, r.customer_consent_method, r.customer_consented_at,"
                + " r.outside_approved_time, r.recorded_by_membership_id FROM visit_contact_record"
                + " r JOIN visit_schedule_item si ON si.coordination_id = r.coordination_id AND"
                + " si.confirmed_request_id = r.visit_request_id WHERE r.office_id = :office AND"
                + " r.coordination_id = :coordination AND r.visit_request_id IS NOT NULL ORDER BY"
                + " r.recorded_at DESC, r.id DESC")
        .param("office", officeId)
        .param("coordination", coordinationId)
        .query(
            (rs, rowNum) ->
                new ConfirmationRow(
                    rs.getLong("id"),
                    rs.getLong("candidate_property_id"),
                    rs.getString("record_kind"),
                    rs.getString("approver_consent_method"),
                    rs.getTimestamp("approver_consented_at").toInstant(),
                    rs.getString("customer_consent_method"),
                    instant(rs.getTimestamp("customer_consented_at")),
                    rs.getBoolean("outside_approved_time"),
                    rs.getLong("recorded_by_membership_id")))
        .list();
  }

  public Map<Long, Set<String>> overriddenRules(Long officeId, Long coordinationId) {
    Map<Long, Set<String>> result = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT visit_request_id, overridden_rules FROM visit_contact_record WHERE office_id ="
                + " :office AND coordination_id = :coordination AND overridden_rules IS NOT NULL"
                + " AND visit_request_id IS NOT NULL")
        .param("office", officeId)
        .param("coordination", coordinationId)
        .query(
            rs -> {
              result.put(
                  rs.getLong("visit_request_id"),
                  Set.of(rs.getString("overridden_rules").split(",")));
            });
    return result;
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }
}
