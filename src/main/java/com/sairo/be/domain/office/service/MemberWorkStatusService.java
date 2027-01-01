package com.sairo.be.domain.office.service;

import com.sairo.be.global.port.MemberWorkHandover.WorkKind;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import java.sql.Date;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class MemberWorkStatusService {

  public record MemberWorkStatus(
      Long membershipId,
      String name,
      String role,
      long customers,
      long properties,
      long tasksTodo,
      long tasksOverdue,
      long sharedTasks,
      long contractsOpen,
      long visitsOpen) {}

  public record WorkStatusResponse(List<MemberWorkStatus> members) {}

  private final JdbcClient jdbcClient;
  private final MemberWorkHandoverService workHandoverService;
  private final Clock clock;
  private final CoOwnerAccess coOwners;

  public MemberWorkStatusService(
      JdbcClient jdbcClient,
      MemberWorkHandoverService workHandoverService,
      Clock clock,
      CoOwnerAccess coOwners) {
    this.jdbcClient = jdbcClient;
    this.workHandoverService = workHandoverService;
    this.clock = clock;
    this.coOwners = coOwners;
  }

  @Transactional(readOnly = true)
  public WorkStatusResponse status(StaffPrincipal owner) {
    Date today = Date.valueOf(TimeRules.displayDate(clock.instant()));
    List<MemberWorkStatus> members =
        jdbcClient
            .sql(
                "SELECT m.id, m.role, u.name, (u.account_status = 'WITHDRAWN') AS withdrawn,"
                    + " m.withdrawn_alias_no,"
                    + " (SELECT count(*) FROM customer c WHERE c.office_id = m.office_id AND"
                    + " c.managing_membership_id = m.id AND c.deleted_at IS NULL AND NOT EXISTS"
                    + " (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id))"
                    + " AS customers,"
                    + " (SELECT count(*) FROM property p WHERE p.office_id = m.office_id AND"
                    + " p.managing_membership_id = m.id AND p.deleted_at IS NULL) AS properties,"
                    + " (SELECT count(*) FROM task t WHERE t.office_id = m.office_id AND"
                    + " t.assignee_membership_id = m.id AND t.status = 'TODO') AS tasks_todo,"
                    + " (SELECT count(*) FROM task t WHERE t.office_id = m.office_id AND"
                    + " t.assignee_membership_id = m.id AND t.status = 'TODO' AND t.due_date <"
                    + " :today) AS tasks_overdue,"
                    + " (SELECT count(*) FROM work_share s JOIN task t ON t.id = s.target_id WHERE"
                    + " s.target_type = 'TASK' AND s.office_id = m.office_id AND s.membership_id ="
                    + " m.id AND t.office_id = m.office_id AND t.status = 'TODO') AS shared_tasks"
                    + " FROM office_membership m JOIN app_user u ON u.id = m.user_id WHERE"
                    + " m.office_id = :office AND m.status = 'APPROVED' AND EXISTS ("
                    + " SELECT 1 FROM office_membership r JOIN office o ON o.id = r.office_id"
                    + " WHERE r.office_id = :office AND r.id = :caller AND r.user_id = :user"
                    + " AND (r.role = 'OWNER' OR (:coOwner AND r.role = 'AGENT'))"
                    + " AND r.status = 'APPROVED'"
                    + " AND o.internal_test_id IS NULL AND NOT billing_internal_test_office(o.id))"
                    + " ORDER BY m.id")
            .param("office", owner.officeId())
            .param("caller", owner.membershipId())
            .param("user", owner.userId())
            .param("coOwner", owner.role() == StaffRole.AGENT && coOwners.managesStaff(owner))
            .param("today", today)
            .query(
                (rs, rowNum) ->
                    new MemberWorkStatus(
                        rs.getLong("id"),
                        WithdrawnMemberDisplay.name(
                            rs.getBoolean("withdrawn"),
                            rs.getString("name"),
                            rs.getObject("withdrawn_alias_no", Integer.class)),
                        rs.getString("role"),
                        rs.getLong("customers"),
                        rs.getLong("properties"),
                        rs.getLong("tasks_todo"),
                        rs.getLong("tasks_overdue"),
                        rs.getLong("shared_tasks"),
                        0L,
                        0L))
            .list();
    List<MemberWorkStatus> result = new ArrayList<>();
    for (MemberWorkStatus row : members) {
      result.add(
          new MemberWorkStatus(
              row.membershipId(),
              row.name(),
              row.role(),
              row.customers(),
              row.properties(),
              row.tasksTodo(),
              row.tasksOverdue(),
              row.sharedTasks(),
              workHandoverService.countOpenContracts(owner.officeId(), row.membershipId()),
              workHandoverService.countOpen(WorkKind.VISIT, owner.officeId(), row.membershipId())));
    }
    return new WorkStatusResponse(result);
  }
}
