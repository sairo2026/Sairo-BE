package com.sairo.be.domain.visit.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class VisitLockRepository {

  public record Head(Long id, Long officeId, Long managerMembershipId, Long customerId) {}

  private final JdbcClient jdbcClient;

  public VisitLockRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<Head> heads(Collection<Long> coordinationIds) {
    if (coordinationIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            "SELECT id, office_id, manager_membership_id, customer_id FROM visit_coordination"
                + " WHERE id IN (:ids) ORDER BY id")
        .param("ids", coordinationIds)
        .query(
            (rs, i) ->
                new Head(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getLong("manager_membership_id"),
                    rs.getObject("customer_id", Long.class)))
        .list();
  }

  public boolean tryLockCoordination(Long coordinationId) {
    return tryLock("visit_coordination WHERE id = :id", "NO KEY UPDATE", coordinationId, null);
  }

  public boolean tryLockProperty(Long officeId, Long propertyId) {
    return tryLock(
        "property WHERE id = :id AND office_id = :office", "NO KEY UPDATE", propertyId, officeId);
  }

  public boolean tryShareProperty(Long propertyId) {
    return tryLock("property WHERE id = :id", "SHARE", propertyId, null);
  }

  public Map<Long, Long> propertyOffices(Collection<Long> propertyIds) {
    Map<Long, Long> offices = new HashMap<>();
    jdbcClient
        .sql("SELECT id, office_id FROM property WHERE id IN (:ids)")
        .param("ids", propertyIds)
        .query(
            rs -> {
              offices.put(rs.getLong("id"), rs.getLong("office_id"));
            });
    return offices;
  }

  private boolean tryLock(String target, String strength, Long id, Long officeId) {
    return jdbcClient
        .sql(
            ("WITH locked AS (SELECT id FROM %1$s FOR %2$s SKIP LOCKED) SELECT EXISTS (SELECT"
                    + " FROM locked) OR NOT EXISTS (SELECT FROM %1$s)")
                .formatted(target, strength))
        .param("id", id)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public void lockApproval(Long approvalId) {
    jdbcClient
        .sql("SELECT id FROM property_access_approval WHERE id = :id FOR NO KEY UPDATE")
        .param("id", approvalId)
        .query(Long.class)
        .list();
  }

  public List<Long> pendingOfApproval(Long approvalId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT coordination_id FROM visit_request WHERE approval_id = :approval AND"
                + " status = 'PENDING' ORDER BY coordination_id")
        .param("approval", approvalId)
        .query(Long.class)
        .list();
  }

  public List<Long> pendingOfGrant(Long approvalId, Long grantId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT coordination_id FROM visit_request WHERE access_grant_id = :grant AND"
                + " approval_id = :approval AND status = 'PENDING' ORDER BY coordination_id")
        .param("grant", grantId)
        .param("approval", approvalId)
        .query(Long.class)
        .list();
  }

  public List<Long> pendingOfGrantedProperty(Long ownerOfficeId, Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT r.coordination_id FROM visit_property_apply_grant g JOIN"
                + " visit_request r ON r.access_grant_id = g.id WHERE g.property_id = :property AND"
                + " g.owner_office_id = :office AND g.revoked_at IS NULL AND r.status = 'PENDING'"
                + " ORDER BY r.coordination_id")
        .param("property", propertyId)
        .param("office", ownerOfficeId)
        .query(Long.class)
        .list();
  }

  public List<Long> grantedApprovals(Long ownerOfficeId, Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT approval_id FROM visit_property_apply_grant WHERE property_id ="
                + " :property AND owner_office_id = :office AND revoked_at IS NULL ORDER BY"
                + " approval_id")
        .param("property", propertyId)
        .param("office", ownerOfficeId)
        .query(Long.class)
        .list();
  }

  public List<Long> upcomingOfApproval(Long approvalId, Instant now) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT si.coordination_id FROM visit_request r JOIN visit_schedule_item si"
                + " ON si.confirmed_request_id = r.id WHERE r.approval_id = :approval AND"
                + " si.result = 'SCHEDULED' AND si.scheduled_end_at > :now ORDER BY"
                + " si.coordination_id")
        .param("approval", approvalId)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .list();
  }

  public List<Long> passedWhileRescheduling(long after, Instant now, int limit) {
    return jdbcClient
        .sql(
            "SELECT c.id FROM (SELECT DISTINCT office_id FROM visit_coordination_status_count"
                + " WHERE status = 'RESCHEDULE_REQUIRED') o JOIN visit_coordination c ON"
                + " c.office_id = o.office_id AND c.status = 'RESCHEDULE_REQUIRED' WHERE c.id >"
                + " :after AND c.reschedule_trigger_type IN ('ACCESS_REVOKED',"
                + " 'SCHEDULE_CHANGED') AND EXISTS (SELECT FROM visit_schedule_item p WHERE"
                + " p.coordination_id = c.id AND p.result = 'SCHEDULED' AND p.scheduled_end_at <="
                + " :now AND p.scheduled_end_at > c.reschedule_raised_at) AND EXISTS (SELECT FROM"
                + " visit_schedule_item n WHERE n.coordination_id = c.id AND n.result ="
                + " 'SCHEDULED' AND n.scheduled_end_at > :now) ORDER BY c.id LIMIT :limit")
        .param("after", after)
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }
}
