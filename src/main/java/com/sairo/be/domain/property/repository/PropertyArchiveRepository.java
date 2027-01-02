package com.sairo.be.domain.property.repository;

import com.sairo.be.global.support.RecentRecords;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyArchiveRepository {

  static final Map<String, String> REFERENCES =
      Map.of(
          "property_owner_occupant", "property_id",
          "customer_property_interest", "property_id",
          "visit_candidate_property", "property_id",
          "contract", "property_id",
          "customer_inquiry", "property_id",
          "property_access_approval", "property_id",
          "visit_property_apply_grant", "property_id",
          "visit_request", "property_id",
          "visit_contact_record", "office_id = :officeId AND property_id",
          "task", "office_id = :officeId AND related_property_id");

  static final List<String> DRAFT_ROW_TABLES =
      List.of("property_offer", "property_field_value", "property_photo", "entity_lifecycle_event");

  private final JdbcClient jdbcClient;

  public PropertyArchiveRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean hasActiveCoordination(long officeId, long propertyId) {
    return exists(
        "SELECT EXISTS (SELECT 1 FROM visit_candidate_property cp JOIN visit_coordination vc"
            + " ON vc.id = cp.coordination_id WHERE cp.property_id = :propertyId AND vc.office_id"
            + " = :officeId AND vc.status NOT IN ('VISIT_COMPLETED','VISIT_INCOMPLETE','CANCELLED'))"
            + " OR EXISTS (SELECT 1 FROM visit_schedule_item s JOIN visit_candidate_property cp"
            + " ON cp.id = s.candidate_property_id AND cp.coordination_id ="
            + " s.coordination_id WHERE cp.property_id = :propertyId AND"
            + " s.result = 'SCHEDULED')",
        officeId,
        propertyId);
  }

  public boolean hasSignedContract(long officeId, long propertyId) {
    return exists(
        "SELECT EXISTS (SELECT 1 FROM contract WHERE property_id = :propertyId AND office_id ="
            + " :officeId AND contract_status = 'SIGNED')",
        officeId,
        propertyId);
  }

  public boolean hasReferences(long officeId, long propertyId) {
    return !findReferenced(officeId, List.of(propertyId)).isEmpty();
  }

  public Set<Long> findReferenced(long officeId, Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return Set.of();
    }
    String sql =
        REFERENCES.entrySet().stream()
            .map(
                reference ->
                    "SELECT p.id FROM property p WHERE p.id IN (:ids) AND EXISTS (SELECT 1 FROM "
                        + reference.getKey()
                        + " WHERE "
                        + reference.getValue()
                        + " = p.id)")
            .collect(Collectors.joining(" UNION "));
    return Set.copyOf(
        jdbcClient
            .sql(sql)
            .param("officeId", officeId)
            .param("ids", propertyIds)
            .query(Long.class)
            .list());
  }

  public void deleteDraftRows(long propertyId) {
    for (String table : DRAFT_ROW_TABLES) {
      jdbcClient
          .sql("DELETE FROM " + table + " WHERE property_id = :propertyId")
          .param("propertyId", propertyId)
          .update();
    }
    jdbcClient
        .sql("DELETE FROM property WHERE id = :propertyId RETURNING office_id")
        .param("propertyId", propertyId)
        .query(Long.class)
        .optional()
        .ifPresent(office -> RecentRecords.forget(jdbcClient, "PROPERTY", office, propertyId));
  }

  private boolean exists(String sql, long officeId, long propertyId) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql(sql)
            .param("propertyId", propertyId)
            .param("officeId", officeId)
            .query(Boolean.class)
            .single());
  }
}
