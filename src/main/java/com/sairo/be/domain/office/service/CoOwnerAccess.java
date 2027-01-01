package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.repository.MembershipRecordRepository;
import com.sairo.be.domain.office.repository.OfficeCoOwnerRepository;
import com.sairo.be.domain.office.repository.OfficeCoOwnerRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.CoOwnerAuthority;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class CoOwnerAccess implements CoOwnerAuthority {

  private final OfficeCoOwnerRepository repository;
  private final boolean enabled;

  public CoOwnerAccess(
      OfficeCoOwnerRepository repository,
      @Value("${sairo.office.co-owner-enabled:false}") boolean enabled) {
    this.repository = repository;
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  @Override
  public boolean allows(Long officeId, Long membershipId, Permission permission) {
    return enabled
        && repository
            .find(officeId, membershipId)
            .filter(row -> !row.suspended())
            .filter(row -> has(row, permission))
            .isPresent();
  }

  public boolean managesStaff(StaffPrincipal principal) {
    return principal.role() == StaffRole.OWNER
        || (principal.role() == StaffRole.AGENT
            && allows(principal.officeId(), principal.membershipId(), Permission.STAFF));
  }

  void requireStaffManager(StaffPrincipal principal, MembershipRecordRepository.Row caller) {
    if (caller != null
        && caller.officeId() == principal.officeId()
        && caller.userId() == principal.userId()
        && caller.status() == OfficeMembershipStatus.APPROVED
        && caller.role() == OfficeMembershipRole.AGENT
        && principal.role() == StaffRole.AGENT
        && managesStaff(principal)) {
      return;
    }
    MembershipRules.requireApprovedOwner(principal, caller);
  }

  public void requireManageable(StaffPrincipal principal, long targetMembershipId) {
    if (principal.role() == StaffRole.OWNER) {
      return;
    }
    if (!managesStaff(principal)
        || principal.membershipId() == targetMembershipId
        || repository.find(principal.officeId(), targetMembershipId).isPresent()) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  public void end(long membershipId, Instant now) {
    if (enabled) {
      repository.end(membershipId, now);
    }
  }

  public void endOfUser(long userId, Instant now) {
    if (enabled) {
      repository.endOfUser(userId, now);
    }
  }

  public void endInOffice(long officeId, Instant now) {
    if (enabled) {
      repository.endInOffice(officeId, now);
    }
  }

  static boolean has(Row row, Permission permission) {
    return permission == Permission.STAFF ? row.staff() : row.consent();
  }
}
