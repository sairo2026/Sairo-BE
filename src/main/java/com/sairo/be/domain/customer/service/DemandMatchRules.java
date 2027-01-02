package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.dto.response.DemandMatchReason;
import com.sairo.be.domain.customer.dto.response.DemandMatchReason.Criterion;
import com.sairo.be.domain.customer.dto.response.DemandMatchReason.Result;
import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.domain.customer.repository.DemandMatchRepository.PropertyRow;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.util.ArrayList;
import java.util.List;

final class DemandMatchRules {

  private DemandMatchRules() {}

  static boolean seesDemand(StaffPrincipal principal, long managingMembershipId) {
    return principal.role() == StaffRole.OWNER || principal.membershipId() == managingMembershipId;
  }

  static List<DemandMatchReason> reasons(
      ConditionRow condition, boolean hasRegions, PropertyRow property) {
    boolean sale = "SALE".equals(condition.dealType());
    boolean monthly = "MONTHLY".equals(condition.dealType());
    List<DemandMatchReason> reasons = new ArrayList<>();
    add(reasons, Criterion.DEAL_TYPE, true);
    if (condition.categoryId() != null) {
      add(reasons, Criterion.CATEGORY, true);
    }
    if (sale && (condition.priceMin() != null || condition.priceMax() != null)) {
      add(reasons, Criterion.SALE_PRICE, property.salePrice() != null);
    }
    if (!sale && (condition.depositMin() != null || condition.depositMax() != null)) {
      add(reasons, Criterion.DEPOSIT, property.depositAmount() != null);
    }
    if (monthly && (condition.rentMin() != null || condition.rentMax() != null)) {
      add(reasons, Criterion.MONTHLY_RENT, property.monthlyRentAmount() != null);
    }
    if (condition.areaMin() != null || condition.areaMax() != null) {
      add(reasons, Criterion.AREA, property.exclusiveArea() != null);
    }
    if (hasRegions) {
      add(reasons, Criterion.REGION, property.addressKnown());
    }
    if (condition.moveInDate() != null) {
      add(
          reasons,
          Criterion.MOVE_IN,
          property.moveInDate() != null && !property.moveInDate().isAfter(condition.moveInDate()));
    }
    return List.copyOf(reasons);
  }

  private static void add(List<DemandMatchReason> reasons, Criterion criterion, boolean known) {
    reasons.add(new DemandMatchReason(criterion, known ? Result.MATCH : Result.CHECK));
  }
}
