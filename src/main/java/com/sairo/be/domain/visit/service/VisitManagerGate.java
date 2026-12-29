package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.domain.office.service.DeputyQuotaService;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class VisitManagerGate {

  private final ManagingMemberDirectory memberDirectory;
  private final DeputyQuotaService deputyQuotaService;

  public VisitManagerGate(
      ManagingMemberDirectory memberDirectory, DeputyQuotaService deputyQuotaService) {
    this.memberDirectory = memberDirectory;
    this.deputyQuotaService = deputyQuotaService;
  }

  public void requireDeputyAllowed(StaffPrincipal principal, Long managerId) {
    if (principal.role() != StaffRole.DEPUTY) {
      return;
    }
    if (!principal.membershipId().equals(managerId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    if (deputyQuotaService.current(principal.officeId()).exceeded()) {
      throw new BusinessException(ErrorCode.DEPUTY_VISIT_LOCKED);
    }
  }

  public void requireAssignable(Long officeId, Long managerId) {
    ManagingMemberDirectory.ManagingMember member =
        memberDirectory
            .find(managerId)
            .filter(found -> found.officeId().equals(officeId))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!"APPROVED".equals(member.status())) {
      throw CustomerInput.invalid(
          "managerMembershipId", FieldErrorCode.NOT_ALLOWED, "승인된 소속만 담당자로 지정할 수 있습니다.");
    }
    if ("DEPUTY".equals(member.role()) && deputyQuotaService.current(officeId).exceeded()) {
      throw new BusinessException(ErrorCode.DEPUTY_VISIT_LOCKED);
    }
  }
}
