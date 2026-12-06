package com.sairo.be.domain.visit.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.AssistantAssignments;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.util.Collection;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 중개보조원은 대표·소속공인중개사가 담당으로 지정한 고객·매물에만 방문 조율을 만들거나 후보를 더할 수 있다. 담당 자격은 본인이 만든 조율 건에서 생기지 않는다. */
@Profile("!migrate")
@Component
public class DeputyAssignmentGate {

  private final AssistantAssignments assignments;

  public DeputyAssignmentGate(AssistantAssignments assignments) {
    this.assignments = assignments;
  }

  /** 주어진 고객 ID 중 하나라도 담당이면 통과한다. 병합 전후 ID를 함께 넘길 수 있다. */
  public void requireAssignedCustomer(StaffPrincipal principal, Long... customerIds) {
    if (principal.role() != StaffRole.DEPUTY) {
      return;
    }
    for (Long customerId : customerIds) {
      if (assignments.isAssignedCustomer(
          principal.officeId(), principal.membershipId(), customerId)) {
        return;
      }
    }
    throw new BusinessException(ErrorCode.FORBIDDEN);
  }

  public void requireAssignedProperties(StaffPrincipal principal, Collection<Long> propertyIds) {
    if (principal.role() != StaffRole.DEPUTY) {
      return;
    }
    for (Long propertyId : propertyIds) {
      if (!assignments.isAssignedProperty(
          principal.officeId(), principal.membershipId(), propertyId)) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
    }
  }
}
