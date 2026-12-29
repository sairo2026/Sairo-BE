package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportWriteGate {

  private final ImportPermissions permissions;
  private final OfficeWriteRestriction writeRestriction;
  private final OfficeConsentRestriction consentRestriction;

  public ImportWriteGate(
      ImportPermissions permissions,
      OfficeWriteRestriction writeRestriction,
      OfficeConsentRestriction consentRestriction) {
    this.permissions = permissions;
    this.writeRestriction = writeRestriction;
    this.consentRestriction = consentRestriction;
  }

  public void require(StaffPrincipal principal, Long batchId) {
    permissions.require(principal, batchId);
    requireOfficeWritable(principal.officeId());
  }

  public boolean officeWritable(Long officeId) {
    return !writeRestriction.businessDataWriteBlocked(officeId)
        && !consentRestriction.customerDataWriteBlocked(officeId);
  }

  public void requireOfficeWritable(Long officeId) {
    if (writeRestriction.businessDataWriteBlocked(officeId)) {
      throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
    consentRestriction.requireWriteAllowed(officeId, CUSTOMER_DATA_SAVE);
  }
}
