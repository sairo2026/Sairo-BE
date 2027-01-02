package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.WorkEditPolicy;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class WorkEditService {

  private final JdbcClient jdbc;
  private final Clock clock;
  private final WorkEditPolicy policy;

  public WorkEditService(JdbcClient jdbc, Clock clock, WorkEditPolicy policy) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.policy = policy;
  }

  /** 소속 공유 잠금과 대상 행 잠금을 획득한 뒤 현재 담당·공유를 다시 확인한다. */
  public void requireEditor(
      StaffPrincipal actor, String type, long targetId, Long manager, boolean manage) {
    if (!canEdit(actor, type, targetId, manager, manage, false, policy.assignedOnly())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  public boolean canEditProperty(
      StaffPrincipal actor, long propertyId, Long manager, boolean manage, boolean importing) {
    return canEdit(
        actor, "PROPERTY", propertyId, manager, manage, importing, policy.assignedOnly());
  }

  public boolean canUndoActivation(
      StaffPrincipal actor, long propertyId, Long manager, boolean managerFilled) {
    boolean sharesIgnored = managerFilled || !policy.assignedOnly();
    return canEdit(actor, "PROPERTY", propertyId, manager, sharesIgnored, true, true);
  }

  private boolean canEdit(
      StaffPrincipal actor,
      String type,
      long targetId,
      Long manager,
      boolean manage,
      boolean importing,
      boolean assignedOnly) {
    return jdbc.sql(
            """
            SELECT EXISTS (
              SELECT FROM office_membership m JOIN app_user u ON u.id = m.user_id
              WHERE m.office_id = :office AND m.id = :member AND m.user_id = :user
                AND m.status = 'APPROVED' AND u.account_status = 'ACTIVE'
                AND (m.role = 'OWNER' OR (m.role = 'AGENT' AND (
                  NOT :assignedOnly OR :assigned OR (:editOnly AND EXISTS (
                    SELECT FROM work_share s
                    WHERE s.office_id = m.office_id AND s.target_type = :type
                      AND s.target_id = :id AND s.membership_id = m.id
                  ))
                )) OR ((m.role = 'AGENT' OR (m.role = 'DEPUTY' AND :importing))
                  AND :unassigned AND :type = 'PROPERTY' AND EXISTS (
                    SELECT FROM entity_lifecycle_event e
                    WHERE e.office_id = m.office_id AND e.entity_type = 'PROPERTY'
                      AND e.property_id = :id AND e.event_type = 'CREATED'
                      AND e.recorded_by_membership_id = m.id
                  )))
            )
            """)
        .param("office", actor.officeId())
        .param("member", actor.membershipId())
        .param("user", actor.userId())
        .param("type", type)
        .param("id", targetId)
        .param("assignedOnly", assignedOnly)
        .param("assigned", actor.membershipId().equals(manager))
        .param("unassigned", manager == null)
        .param("editOnly", !manage)
        .param("importing", importing)
        .query(Boolean.class)
        .single();
  }

  public void record(
      StaffPrincipal actor, String type, long targetId, long version, Changes changes) {
    if (changes.keys.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            INSERT INTO work_edit_event
              (office_id, target_type, target_id, version, actor_membership_id, changed_fields, created_at)
            VALUES (:office, :type, :id, :version, :member, string_to_array(:fields, ','), :now)
            """)
        .param("office", actor.officeId())
        .param("type", type)
        .param("id", targetId)
        .param("version", version)
        .param("member", actor.membershipId())
        .param("fields", String.join(",", changes.keys))
        .param("now", Timestamp.from(clock.instant()))
        .update();
  }

  /** 입력 원문이나 변경 전·후 값은 보관하지 않는다. */
  public static final class Changes {
    private final Set<String> keys = new TreeSet<>();

    public void compare(String key, Object before, Object after) {
      boolean same =
          before instanceof BigDecimal left && after instanceof BigDecimal right
              ? left.compareTo(right) == 0
              : java.util.Objects.equals(before, after);
      if (!same) {
        keys.add(key);
      }
    }
  }
}
