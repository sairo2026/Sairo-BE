package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.office.service.DeputyQuotaService;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.entity.VisitApproverCondition;
import com.sairo.be.domain.visit.entity.VisitCandidateProperty;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.entity.VisitRequest;
import com.sairo.be.global.port.ApplyGrantPort;
import com.sairo.be.global.port.OfficeWriteRestriction;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class VisitConfirmationCheck {

  private final FeasibilityContextFactory contextFactory;
  private final ApplyGrantPort applyGrants;
  private final ManagingMemberDirectory memberDirectory;
  private final DeputyQuotaService deputyQuotaService;
  private final OfficeWriteRestriction writeRestriction;

  public VisitConfirmationCheck(
      FeasibilityContextFactory contextFactory,
      ApplyGrantPort applyGrants,
      ManagingMemberDirectory memberDirectory,
      DeputyQuotaService deputyQuotaService,
      OfficeWriteRestriction writeRestriction) {
    this.contextFactory = contextFactory;
    this.applyGrants = applyGrants;
    this.memberDirectory = memberDirectory;
    this.deputyQuotaService = deputyQuotaService;
    this.writeRestriction = writeRestriction;
  }

  public List<String> violated(
      VisitRequest request,
      Instant start,
      Instant end,
      PropertyAccessApproval approval,
      VisitCoordination coordination,
      VisitCandidateProperty candidate,
      Optional<VisitApproverCondition> active,
      Instant now,
      Long excludedItemId) {
    List<String> violated = new ArrayList<>();
    if (active.isEmpty()) {
      violated.add(ApproverConditionEvaluator.CONDITION_EXPIRED);
    } else {
      violated.addAll(
          VisitFeasibility.violated(
              contextFactory.build(
                  coordination,
                  candidate,
                  approval,
                  active.get(),
                  request.getApplicantMembershipId(),
                  excludedItemId),
              start,
              end,
              now,
              false));
    }
    if (!permitted(request, approval, now)
        && !violated.contains(VisitRequestChecker.NO_PERMISSION)) {
      violated.add(VisitRequestChecker.NO_PERMISSION);
    }
    if (deputyLocked(request, coordination)) {
      violated.add(VisitFeasibility.DEPUTY_VISIT_LOCKED);
    }
    violated.sort(Comparator.comparingInt(VisitFeasibility.RULE_ORDER::indexOf));
    return violated;
  }

  private boolean permitted(VisitRequest request, PropertyAccessApproval approval, Instant now) {
    return approval.isPrimary()
        && approval.isUsableAt(now)
        && !writeRestriction.restricted(request.getPropertyOfficeId())
        && (request.getAccessGrantId() == null
            || applyGrants
                .findActiveGrantId(
                    request.getApplicantOfficeId(),
                    request.getApplicantMembershipId(),
                    approval.getId(),
                    request.getPropertyId())
                .isPresent());
  }

  private boolean deputyLocked(VisitRequest request, VisitCoordination coordination) {
    return memberDirectory
            .find(coordination.getManagerMembershipId())
            .filter(member -> "DEPUTY".equals(member.role()))
            .isPresent()
        && deputyQuotaService.current(request.getApplicantOfficeId()).exceeded();
  }
}
