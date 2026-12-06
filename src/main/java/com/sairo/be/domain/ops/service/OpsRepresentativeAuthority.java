package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.RepresentativeAuthority;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 대표 단독 결정. 대표 여부는 세션의 역할 목록이 아니라 결정하는 트랜잭션 안에서 DB 역할 행을 잠가 확인한다. 같은 행을 잠그는 역할 회수·계정 비활성화와 순서가
 * 정해지므로, 회수가 먼저 끝나면 이 결정은 거절된다.
 */
@Profile("!migrate")
@Service
public class OpsRepresentativeAuthority implements RepresentativeAuthority {

  private final JdbcClient jdbc;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final Clock clock;

  public OpsRepresentativeAuthority(
      JdbcClient jdbc, OpsAuditLogRepository auditLog, OperatorStepUpState stepUp, Clock clock) {
    this.jdbc = jdbc;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.clock = clock;
  }

  @Override
  public boolean permitsDecision(
      long actorId, String action, String targetType, Long targetId, Long... counterparties) {
    boolean self = false;
    for (Long party : counterparties) {
      self |= party != null && party == actorId;
    }
    if (!self) {
      return true;
    }
    if (!holds(actorId)) {
      return false;
    }
    stepUp.require(currentSession());
    auditLog.insert(
        actorId,
        DECISION_ACTION,
        targetType,
        targetId,
        "action=" + action + " basis=REPRESENTATIVE_SOLE_AUTHORITY",
        clock.instant());
    return true;
  }

  @Override
  public boolean holds(long operatorId) {
    return jdbc.sql(
            """
            SELECT a.id FROM operator_account a
              JOIN operator_role_assignment r ON r.operator_account_id = a.id
             WHERE a.id = :id AND a.status = 'ACTIVE' AND r.role = 'REPRESENTATIVE'
               FOR SHARE OF a, r
            """)
        .param("id", operatorId)
        .query(Long.class)
        .optional()
        .isPresent();
  }

  private static HttpSession currentSession() {
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request) {
      HttpSession session = request.getRequest().getSession(false);
      if (session != null) {
        return session;
      }
    }
    throw new BusinessException(ErrorCode.STEP_UP_REQUIRED);
  }
}
