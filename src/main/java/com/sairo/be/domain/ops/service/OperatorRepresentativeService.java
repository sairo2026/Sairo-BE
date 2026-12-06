package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.ops.dto.response.OpsConsoleResponses.OperatorRepresentativeResponse;
import com.sairo.be.domain.ops.entity.OperatorStatus;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.security.RepresentativeAuthority;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 대표 권한의 지정·회수. 지금 활성 대표인 운영자만 5분 재인증 뒤 실행한다. 일반 운영자는 보안관리자라도 대표 권한을 얻거나 바꾸거나 회수할 수 없다. 마지막 활성 대표는
 * 회수할 수 없고(DB 트리거도 같은 규칙을 지킨다), 대상 운영자의 세션과 신뢰 기기는 모두 끝낸다.
 */
@Profile("!migrate")
@Service
public class OperatorRepresentativeService {

  static final String REPRESENTATIVE_LOCK = "ops:representative";

  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorTrustedDeviceService trustedDevices;
  private final RepresentativeAuthority representatives;
  private final OperatorStepUpState stepUp;
  private final PrincipalSessions sessions;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public OperatorRepresentativeService(
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorTrustedDeviceService trustedDevices,
      RepresentativeAuthority representatives,
      OperatorStepUpState stepUp,
      PrincipalSessions sessions,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.trustedDevices = trustedDevices;
    this.representatives = representatives;
    this.stepUp = stepUp;
    this.sessions = sessions;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  @Transactional
  public OperatorRepresentativeResponse grant(
      long actorId, long targetId, String reason, HttpSession session) {
    stepUp.require(session);
    advisoryLock.lockForTransaction(REPRESENTATIVE_LOCK);
    requireRepresentative(actorId);
    var target =
        accounts
            .lockById(targetId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (target.status() != OperatorStatus.ACTIVE
        || !accounts.isRepresentativeEligible(targetId)
        || accounts.roles(targetId).contains(OperatorRole.REPRESENTATIVE)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant();
    accounts.grantRepresentative(actorId, targetId);
    auditLog.insert(
        actorId,
        "OPERATOR_REPRESENTATIVE_GRANTED",
        "OPERATOR",
        targetId,
        "reason=" + reason.strip(),
        now);
    return finish(actorId, targetId, now);
  }

  @Transactional
  public OperatorRepresentativeResponse revoke(
      long actorId, long targetId, String reason, HttpSession session) {
    stepUp.require(session);
    advisoryLock.lockForTransaction(REPRESENTATIVE_LOCK);
    requireRepresentative(actorId);
    accounts
        .lockById(targetId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!accounts.roles(targetId).contains(OperatorRole.REPRESENTATIVE)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (accounts.countOtherActiveRepresentatives(targetId) == 0) {
      throw new BusinessException(ErrorCode.LAST_REPRESENTATIVE);
    }
    Instant now = clock.instant();
    accounts.revokeRepresentative(actorId, targetId);
    auditLog.insert(
        actorId,
        "OPERATOR_REPRESENTATIVE_REVOKED",
        "OPERATOR",
        targetId,
        "reason=" + reason.strip(),
        now);
    return finish(actorId, targetId, now);
  }

  private void requireRepresentative(long actorId) {
    if (!representatives.holds(actorId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private OperatorRepresentativeResponse finish(long actorId, long targetId, Instant now) {
    trustedDevices.revokeAll(actorId, targetId, now);
    String principalName = PrincipalSessions.operatorPrincipalName(targetId);
    int sessionCount = sessions.list(principalName).size();
    AfterCommit.run(() -> sessions.terminateAll(principalName));
    List<OperatorRole> roles = accounts.roles(targetId);
    return new OperatorRepresentativeResponse(
        targetId,
        roles.contains(OperatorRole.REPRESENTATIVE),
        roles.stream().map(Enum::name).toList(),
        sessionCount,
        accounts.countActiveRepresentatives());
  }
}
