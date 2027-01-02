package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ImportPermissions {
  private final JdbcClient jdbc;

  public ImportPermissions(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record Result(boolean allowed) {}

  public record Access(boolean owner, boolean assigns, boolean imports) {}

  private record Member(long id, long userId, long version, String role) {}

  @Transactional
  public Result mine(StaffPrincipal actor) {
    Member me = current(actor);
    return new Result("OWNER".equals(me.role()) || granted(actor.officeId(), me));
  }

  @Transactional
  public Access access(StaffPrincipal actor) {
    Member me = current(actor);
    boolean owner = "OWNER".equals(me.role());
    return new Access(owner, !"DEPUTY".equals(me.role()), owner || granted(actor.officeId(), me));
  }

  @Transactional
  public Result inspect(StaffPrincipal actor, long membershipId) {
    requireOwner(actor);
    return new Result(granted(actor.officeId(), employee(actor, membershipId, false)));
  }

  @Transactional
  public Result set(StaffPrincipal actor, long membershipId, boolean allowed) {
    requireOwner(actor);
    Member target = employee(actor, membershipId, true);
    Decision latest = decision(actor.officeId(), target);
    // 기본 차단이나 소속 버전 만료는 대표가 명시적으로 회수한 기록이 아니다.
    // 지금 차단되어 있어도 이후 역할 변경에 대비해 첫 명시 회수를 남긴다.
    if (allowed ? !latest.effective() : !latest.revoked()) {
      jdbc.sql(
              """
              INSERT INTO import_permission_event
                (office_id, membership_id, membership_version, allowed, actor_membership_id)
              VALUES (:office, :member, :version, :allowed, :actor)
              """)
          .param("office", actor.officeId())
          .param("member", target.id())
          .param("version", target.version())
          .param("allowed", allowed)
          .param("actor", actor.membershipId())
          .update();
    }
    return new Result(allowed);
  }

  // Recheck inside the row transaction, including jobs already queued at revocation.
  @Transactional
  public void require(StaffPrincipal actor, Long batchId) {
    Member me = current(actor);
    if ("OWNER".equals(me.role())) {
      return;
    }
    if (!granted(actor.officeId(), me)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (batchId == null) {
      return;
    }
    String type =
        jdbc.sql(
                """
                SELECT target_type FROM import_batch
                 WHERE id = :id AND office_id = :office AND uploaded_by_membership_id = :member
                """)
            .param("id", batchId)
            .param("office", actor.officeId())
            .param("member", me.id())
            .query(String.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if ("DEPUTY".equals(me.role()) && "CONTRACT".equals(type)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  @Transactional
  public void requireAgentOrOwner(StaffPrincipal actor) {
    if ("DEPUTY".equals(current(actor).role())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  @Transactional
  public void requireOwner(StaffPrincipal actor) {
    if (actor.role() != StaffRole.OWNER || !"OWNER".equals(current(actor).role())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private Member current(StaffPrincipal actor) {
    if (actor.membershipId() == null || actor.officeId() == null || actor.role() == null) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Member me = member(actor.officeId(), actor.membershipId(), false, ErrorCode.FORBIDDEN);
    if (!actor.role().name().equals(me.role())
        || !Long.valueOf(me.userId()).equals(actor.userId())) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return me;
  }

  private Member employee(StaffPrincipal actor, long membershipId, boolean update) {
    if (actor.membershipId() == membershipId) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    Member target = member(actor.officeId(), membershipId, update, ErrorCode.RESOURCE_NOT_FOUND);
    if (!"AGENT".equals(target.role()) && !"DEPUTY".equals(target.role())) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    return target;
  }

  private Member member(long officeId, long id, boolean update, ErrorCode missing) {
    String sql =
        """
        SELECT m.id, m.user_id, m.version, m.role FROM office_membership m
          JOIN app_user u ON u.id = m.user_id AND u.account_status = 'ACTIVE'
         WHERE m.id = :id AND m.office_id = :office AND m.status = 'APPROVED'
        """;
    return jdbc.sql(sql + (update ? " FOR UPDATE OF m FOR SHARE OF u" : " FOR SHARE OF m, u"))
        .param("id", id)
        .param("office", officeId)
        .query((rs, n) -> new Member(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4)))
        .optional()
        .orElseThrow(() -> new BusinessException(missing));
  }

  private record Decision(boolean effective, boolean revoked) {}

  private boolean granted(long officeId, Member target) {
    return decision(officeId, target).effective();
  }

  private Decision decision(long officeId, Member target) {
    boolean agent = "AGENT".equals(target.role());
    return jdbc.sql(
            """
            SELECT allowed AND (:agent OR membership_version = :version), NOT allowed
              FROM import_permission_event WHERE office_id = :office AND membership_id = :member
             ORDER BY id DESC LIMIT 1
            """)
        .param("office", officeId)
        .param("member", target.id())
        .param("version", target.version())
        .param("agent", agent)
        .query((rs, n) -> new Decision(rs.getBoolean(1), rs.getBoolean(2)))
        .optional()
        .orElse(new Decision(agent, false));
  }
}
