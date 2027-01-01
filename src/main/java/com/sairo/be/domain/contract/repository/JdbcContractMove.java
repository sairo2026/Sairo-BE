package com.sairo.be.domain.contract.repository;

import com.sairo.be.global.port.ContractWorkHooks;
import com.sairo.be.global.port.DesignatedWorkMove;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.sql.Timestamp;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class JdbcContractMove implements DesignatedWorkMove {

  private record Row(long manager, String status, long version) {}

  private static final Set<String> OPEN = Set.of("DRAFT", "SIGNED");

  private final JdbcClient jdbcClient;
  private final ContractWorkHooks workHooks;
  private final WorkAssignmentEvents assignmentEvents;
  private final ContractRepository contracts;

  public JdbcContractMove(
      JdbcClient jdbcClient,
      ContractWorkHooks workHooks,
      WorkAssignmentEvents assignmentEvents,
      ContractRepository contracts) {
    this.jdbcClient = jdbcClient;
    this.workHooks = workHooks;
    this.assignmentEvents = assignmentEvents;
    this.contracts = contracts;
  }

  @Override
  public Kind kind() {
    return Kind.CONTRACT;
  }

  @Override
  public boolean accepts(long officeId, long membershipId) {
    return contracts.isContractManager(officeId, membershipId);
  }

  @Override
  public Outcome move(Request request) {
    Row row =
        jdbcClient
            .sql(
                "SELECT managing_membership_id, contract_status, version FROM contract WHERE id ="
                    + " :id AND office_id = :office FOR UPDATE")
            .param("id", request.id())
            .param("office", request.officeId())
            .query((rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getLong(3)))
            .optional()
            .orElse(null);
    if (row == null) {
      return new Outcome(Result.NOT_FOUND, null);
    }
    if (row.manager() == request.toMembershipId()) {
      return new Outcome(Result.ALREADY_ASSIGNED, row.version());
    }
    if (row.manager() != request.fromMembershipId()
        || (request.assignmentEventId() != null
            && !assignmentEvents.isLatest(
                request.officeId(), kind().name(), request.id(), request.assignmentEventId()))) {
      return new Outcome(Result.ASSIGNEE_CHANGED, row.version());
    }
    if (!OPEN.contains(row.status())) {
      return new Outcome(Result.CLOSED, row.version());
    }
    if (request.expectedVersion() != null && request.expectedVersion() != row.version()) {
      return new Outcome(Result.VERSION_CONFLICT, row.version());
    }
    jdbcClient
        .sql(
            "UPDATE contract SET managing_membership_id = :to, updated_at = :now, version ="
                + " version + 1 WHERE id = :id")
        .param("to", request.toMembershipId())
        .param("now", Timestamp.from(request.now()))
        .param("id", request.id())
        .update();
    workHooks.contractChanged(request.id());
    return new Outcome(Result.MOVED, row.version() + 1);
  }
}
