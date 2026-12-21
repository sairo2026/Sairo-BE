package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.request.OpsOnsiteRequests;
import com.sairo.be.domain.ops.dto.response.OpsOnsiteResponses;
import com.sairo.be.domain.ops.dto.response.OpsRegistrationResponse;
import com.sairo.be.domain.ops.service.OfficeOnsiteApprovalService;
import com.sairo.be.domain.ops.service.OfficeOnsiteDesignationService;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole(OperatorRole.REVIEW)
@Tag(name = "OPS", description = "현장 확인 기반 간편 승인")
public class OfficeOnsiteApprovalController {

  private final OfficeOnsiteDesignationService designationService;
  private final OfficeOnsiteApprovalService approvalService;
  private final OperatorStepUpState stepUp;

  public OfficeOnsiteApprovalController(
      OfficeOnsiteDesignationService designationService,
      OfficeOnsiteApprovalService approvalService,
      OperatorStepUpState stepUp) {
    this.designationService = designationService;
    this.approvalService = approvalService;
    this.stepUp = stepUp;
  }

  @Operation(summary = "현장 확인 대상 지정 제안", description = "승인 전에는 효력이 없다. 제안자와 다른 심사 운영자가 승인해야 한다.")
  @RequiresLaunchFeature(Feature.OFFICE_ONSITE_APPROVAL)
  @ResponseStatus(HttpStatus.CREATED)
  @PostMapping("/office-onsite-designations")
  public OpsOnsiteResponses.Designation propose(
      @Valid @RequestBody OpsOnsiteRequests.DesignationProposeRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal) {
    return designationService.propose(principal.operatorId(), request);
  }

  @Operation(summary = "현장 확인 대상 지정 목록", description = "status를 생략하면 모든 상태를 최신순으로 돌려준다.")
  @RequiresLaunchFeature(Feature.OFFICE_ONSITE_APPROVAL)
  @GetMapping("/office-onsite-designations")
  public PageResponse<OpsOnsiteResponses.Designation> list(
      @RequestParam(required = false) String status,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    return designationService.list(status, PageQuery.of(page, size));
  }

  @Operation(summary = "현장 확인 대상 지정 승인", description = "5분 재인증이 필요하다. 제안자와 다른 운영자만 승인할 수 있다.")
  @RequiresLaunchFeature(Feature.OFFICE_ONSITE_APPROVAL)
  @PostMapping("/office-onsite-designations/{designationId}/approve")
  public OpsOnsiteResponses.Designation approveDesignation(
      @PathVariable Long designationId,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return designationService.approve(principal.operatorId(), designationId);
  }

  @Operation(summary = "현장 확인 대상 지정 회수", description = "5분 재인증이 필요하다. 아직 쓰이지 않은 지정만 회수한다.")
  @RequiresLaunchFeature(Feature.OFFICE_ONSITE_APPROVAL)
  @PostMapping("/office-onsite-designations/{designationId}/revoke")
  public OpsOnsiteResponses.Designation revokeDesignation(
      @PathVariable Long designationId,
      @Valid @RequestBody OpsOnsiteRequests.DesignationRevokeRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return designationService.revoke(principal.operatorId(), designationId, request);
  }

  @Operation(
      summary = "현장 확인 기록",
      description =
          "5분 재인증이 필요하다. 승인된 지정이 있는 신청에만 남길 수 있고 기록은 고칠 수 없다. 공식 자료 확인은 운영자 수기이며"
              + " 조회 성공이 대표 권한 확인을 대신하지 않는다.")
  @RequiresLaunchFeature(Feature.OFFICE_ONSITE_APPROVAL)
  @PostMapping("/office-registrations/{registrationId}/onsite-check")
  public OpsOnsiteResponses.Check recordCheck(
      @PathVariable Long registrationId,
      @Valid @RequestBody OpsOnsiteRequests.CheckRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return approvalService.recordCheck(principal.operatorId(), registrationId, request);
  }

  @Operation(
      summary = "현장 확인 기반 인증 승인",
      description =
          "5분 재인증이 필요하다. 현장 확인을 기록한 운영자와 다른 운영자가 가장 최근 READY 기록을 지정해 승인하며 증빙 서류 없이"
              + " 사무소와 대표 소속을 만든다.")
  @RequiresLaunchFeature({Feature.OFFICE_ONSITE_APPROVAL, Feature.OFFICE_ADMISSION})
  @PostMapping("/office-registrations/{registrationId}/approve-onsite")
  public OpsRegistrationResponse approveOnsite(
      @PathVariable Long registrationId,
      @Valid @RequestBody OpsOnsiteRequests.ApproveRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return approvalService.approveOnsite(principal.operatorId(), registrationId, request);
  }
}
