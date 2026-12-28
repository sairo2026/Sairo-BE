package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ImportCustomerManagerIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private ImportRecordBodyBuilder builder;

  @Test
  void deputyUsesOnlyTheApprovedOwnerOfTheCurrentOffice() {
    newStaff(OfficeMembershipRole.OWNER);
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var principal =
        new StaffPrincipal(
            deputy.user().getId(),
            deputy.membership().getId(),
            owner.office().getId(),
            "staff",
            StaffRole.DEPUTY);
    var values = Map.<String, Object>of(ImportTargetFields.CUSTOMER_NAME, "sample");
    var until = LocalDate.of(2030, 1, 1);
    assertThat(builder.customer(principal, values, until).get("managingMembershipId").longValue())
        .isEqualTo(owner.membership().getId());
    var missing = new StaffPrincipal(1L, 2L, -1L, "staff", StaffRole.DEPUTY);
    assertThatThrownBy(() -> builder.customer(missing, values, until))
        .isInstanceOf(BusinessException.class);
  }
}
