package com.sairo.be.domain.office.controller;

import com.sairo.be.domain.office.dto.request.MembershipApproveRequest;
import com.sairo.be.domain.office.dto.request.MembershipCreateRequest;
import com.sairo.be.domain.office.dto.request.MembershipInviteRequest;
import com.sairo.be.domain.office.dto.request.MembershipLegalIdentityRequest;
import com.sairo.be.domain.office.dto.request.MembershipReasonRequest;
import com.sairo.be.domain.office.dto.request.MembershipRoleUpdateRequest;
import com.sairo.be.domain.office.dto.response.MembershipDetailResponse;
import com.sairo.be.domain.office.dto.response.MembershipInvitationAcceptResponse;
import com.sairo.be.domain.office.dto.response.MembershipInvitationResponse;
import com.sairo.be.domain.office.dto.response.MembershipLegalIdentityResponse;
import com.sairo.be.domain.office.dto.response.MembershipResultResponse;
import com.sairo.be.domain.office.dto.response.MembershipRoleUpdateResponse;
import com.sairo.be.domain.office.dto.response.MembershipStatusResponse;
import com.sairo.be.domain.office.dto.response.OfficeSearchItemResponse;
import com.sairo.be.domain.office.service.InvitationPrivacy;
import com.sairo.be.domain.office.service.MemberWorkStatusService;
import com.sairo.be.domain.office.service.MembershipAdminService;
import com.sairo.be.domain.office.service.MembershipApplicationService;
import com.sairo.be.domain.office.service.MembershipDecisionService;
import com.sairo.be.domain.office.service.MembershipInvitationService;
import com.sairo.be.domain.office.service.OfficeSearchService;
import com.sairo.be.domain.office.service.WorkHandoverCommandService;
import com.sairo.be.global.port.CoOwnerAuthority;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.CoOwnerAllowed;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api")
@Tag(name = "MEMBER", description = "소속 참여, 초대, 승인, 역할과 접근 관리")
public class MembershipController {

  private final OfficeSearchService searchService;
  private final MembershipApplicationService applicationService;
  private final MembershipDecisionService decisionService;
  private final MembershipInvitationService invitationService;
  private final InvitationPrivacy invitationPrivacy;
  private final MembershipAdminService adminService;
  private final WorkHandoverCommandService workHandoverService;
  private final MemberWorkStatusService workStatusService;

  public MembershipController(
      OfficeSearchService searchService,
      MembershipApplicationService applicationService,
      MembershipDecisionService decisionService,
      MembershipInvitationService invitationService,
      InvitationPrivacy invitationPrivacy,
      MembershipAdminService adminService,
      WorkHandoverCommandService workHandoverService,
      MemberWorkStatusService workStatusService) {
    this.searchService = searchService;
    this.applicationService = applicationService;
    this.decisionService = decisionService;
    this.invitationService = invitationService;
    this.invitationPrivacy = invitationPrivacy;
    this.adminService = adminService;
    this.workHandoverService = workHandoverService;
    this.workStatusService = workStatusService;
  }

  @Operation(
      summary = "참여할 사무소 검색",
      description =
          "인증 완료된 미폐업 사무소만 찾는다. name(부분 일치, region 없이 쓰면 2자 이상)으로 찾거나, 번호 정확 검색인 licenseNumber(개설등록번호) 또는"
              + " businessRegistrationNumber(사업자등록번호, 숫자 10자리)를 쓴다. region(선택, 이름 검색에만 적용)은 등록관청과 주소의 시·도·시·군·구 부분에만 맞추며 도로명·상세 주소에는"
              + " 맞추지 않는다. 번호 검색은 일치하는 사무소를 모두(요청 크기 10·25·50·100, 기본 25로 페이지를 나눠) 돌려주므로 같은 번호의 지점은 regionLabel과 licenseNumberMasked로 구분한다."
              + " 조건이 하나도 없거나 region 없는 name이 2자 미만이면 400이다."
              + " 응답은 사무소 식별자, 사무소명, 지역(regionLabel), 등록관청, 가린 개설등록번호(licenseNumberMasked)까지만 담고 사업자등록번호·대표 이름·연락처·상세 주소는 담지"
              + " 않는다. size는 10, 25, 50, 100 중 하나이고 기본은 25다. 호출 한도는 사용자당 분당 30회, 번호 검색은 10분당 10회이며 넘으면 429다.")
  @GetMapping("/offices/search")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public PageResponse<OfficeSearchItemResponse> search(
      @RequestParam(required = false) String businessRegistrationNumber,
      @RequestParam(required = false) String licenseNumber,
      @RequestParam(required = false) String name,
      @RequestParam(required = false) String region,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return searchService.search(
        principal.userId(), businessRegistrationNumber, licenseNumber, name, region, page, size);
  }

  @Operation(
      summary = "참여할 사무소 자동완성",
      description =
          "q(2자 이상)로 시작하거나 포함하는 사무소를 이름 앞부분 일치 우선으로 최대 10건 돌려준다. 총 건수는 계산하지 않는다. 숫자와 하이픈만 있는 q는 번호 열거를 막기 위해"
              + " 400이다. 호출 한도는 사용자당 분당 60회이며 넘으면 429다.")
  @GetMapping("/offices/suggest")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public List<OfficeSearchItemResponse> suggest(
      @RequestParam(required = false) String q,
      @RequestParam(required = false) String region,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return searchService.suggest(principal.userId(), q, region);
  }

  @Operation(summary = "기존 사무소 참여 요청")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/offices/{officeId}/memberships")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  @ResponseStatus(HttpStatus.CREATED)
  public MembershipResultResponse create(
      @PathVariable Long officeId,
      @RequestBody MembershipCreateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return applicationService.create(principal.userId(), officeId, request);
  }

  @Operation(summary = "본인의 최신 참여 요청·초대 상태 조회")
  @GetMapping("/memberships/me")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public MembershipStatusResponse latest(@AuthenticationPrincipal StaffPrincipal principal) {
    return applicationService.latest(principal.userId());
  }

  @Operation(summary = "참여 요청 취소")
  @PostMapping("/memberships/{membershipId}/cancel")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public MembershipResultResponse cancel(
      @PathVariable Long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return applicationService.cancel(principal.userId(), membershipId);
  }

  @Operation(summary = "참여 거절 재신청 시작", description = "거절된 행을 해결됨으로 표시하고 새 참여 요청을 만든다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/memberships/{membershipId}/reapplication-start")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public MembershipResultResponse startReapplication(
      @PathVariable Long membershipId,
      @RequestBody MembershipCreateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return applicationService.startReapplication(principal.userId(), membershipId, request);
  }

  @Operation(
      summary = "초대 수락",
      description = "초대 대상 본인이 수락한다. 일반 초대는 본문 없이 수락하며 중개보조원 초대일 때만 확인 입력을 받는다. 승인은 대표가 이어서 한다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/memberships/{membershipId}/accept-invitation")
  @RequiresAccess(AccessPermission.AUTHENTICATED)
  public MembershipInvitationAcceptResponse acceptInvitation(
      @PathVariable Long membershipId,
      @RequestBody MembershipCreateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return applicationService.acceptInvitation(principal.userId(), membershipId, request);
  }

  @Operation(
      summary = "참여 요청 승인",
      description =
          "본문 legalStatus에 대표가 확인한 법적 신분(ASSISTANT, NOT_ASSISTANT, UNCONFIRMED)을 보내면 기록한다. 이미 중개보조원으로 접수된 요청에 NOT_ASSISTANT를 보내면"
              + " 409(LEGAL_IDENTITY_ROLE_MISMATCH)다. 중개보조원 5배 한도를 넘으면 409다. 이 대표 계정이 해당 사무소에서 처음 승인할 때는 본문의 legalNoticeConfirmation에"
              + " 법적 고지 확인을 함께 보낸다(강제 설정이 켜진 뒤에는 없으면 400, 현행 문구와 다르면 409 LEGAL_NOTICE_STALE).")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/memberships/{membershipId}/approve")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipResultResponse approve(
      @PathVariable Long membershipId,
      @RequestBody(required = false) MembershipApproveRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return decisionService.approve(
        principal,
        membershipId,
        request == null ? null : request.legalStatus(),
        request == null ? null : request.legalNoticeConfirmation());
  }

  @Operation(
      summary = "구성원의 진행 중 고객·매물·수동 업무를 지정한 구성원에게 일괄 인계",
      description =
          "대표만 호출한다. 받는 구성원은 같은 사무소의 승인된 대표 또는 중개사여야 한다(중개보조원 불가). kinds(CUSTOMER, PROPERTY, TASK)를 생략하면"
              + " 모두 넘긴다. TASK는 사람이 만든 진행 중 업무만 넘기고 방문·계약에서 파생된 자동 업무와 진행 중 방문 조율·계약은 원래 담당자에게 남는다."
              + " 남은 계약·방문 건수는 contractsNotHandedOver, visitsNotHandedOver로 알린다. 완료·취소·과거 기록은 바꾸지 않는다."
              + " Idempotency-Key 헤더를 보내면 같은 키의 재요청은 다시 넘기지 않고 첫 응답을 돌려준다.")
  @PostMapping("/offices/current/memberships/{membershipId}/work-handover")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public WorkHandoverCommandService.WorkHandoverResult handOverWork(
      @PathVariable Long membershipId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return workHandoverService.handOver(principal, membershipId, body, idempotencyKey);
  }

  @Operation(
      summary = "구성원별 업무 현황",
      description =
          "대표 전용이다. 승인된 구성원마다 담당 고객·매물 수, 진행 중 업무 수, 기한이 지난 진행 중 업무 수, 공동 담당으로 지정된 진행 중 업무 수,"
              + " 진행 중 계약 수, 방문 조율 수를 돌려준다.")
  @GetMapping("/offices/current/work-status")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MemberWorkStatusService.WorkStatusResponse workStatus(
      @AuthenticationPrincipal StaffPrincipal principal) {
    return workStatusService.status(principal);
  }

  @Operation(summary = "참여 요청 거절")
  @PostMapping("/memberships/{membershipId}/reject")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipResultResponse reject(
      @PathVariable Long membershipId,
      @Valid @RequestBody MembershipReasonRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return decisionService.reject(principal, membershipId, request.reason());
  }

  @Operation(
      summary = "구성원 초대",
      description =
          "사이로에 가입된 계정의 이메일로 대기 소속을 만들고 안내 메일을 보낸다. 메일은 저장 후 발송하므로 발송에 실패하면 초대는 저장된 채 503(EMAIL_DELIVERY_UNAVAILABLE)을"
              + " 돌려주며, 이때는 재발송을 사용한다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/offices/current/memberships/invite")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  @ResponseStatus(HttpStatus.CREATED)
  public MembershipInvitationResponse invite(
      @Valid @RequestBody MembershipInviteRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return invitationPrivacy.enabled()
        ? invitationService.invite(principal, request)
        : decisionService.invite(principal, request);
  }

  @Operation(summary = "초대 취소")
  @PostMapping("/memberships/{membershipId}/invitation/cancel")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipResultResponse cancelInvitation(
      @PathVariable Long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return decisionService.cancelInvitation(principal, membershipId);
  }

  @Operation(
      summary = "초대 재발송",
      description =
          "만료 시각을 새로 7일로 갱신하고 안내 메일을 다시 보낸다. 발송에 실패하면 갱신은 저장된 채 503(EMAIL_DELIVERY_UNAVAILABLE)을 돌려준다.")
  @RequiresLaunchFeature(Feature.OFFICE_ADMISSION)
  @PostMapping("/memberships/{membershipId}/invitation/resend")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipInvitationResponse resendInvitation(
      @PathVariable Long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return decisionService.resendInvitation(principal, membershipId);
  }

  @Operation(summary = "구성원 상세와 인계될 업무 건수", description = "대표 전용이다.")
  @GetMapping("/memberships/{membershipId}")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipDetailResponse detail(
      @PathVariable Long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return decisionService.detail(principal, membershipId);
  }

  @Operation(
      summary = "역할 변경",
      description =
          "재인증이 필요하고 If-Match에 소속 version을 보낸다. 중개보조원으로 확인된 구성원을 직원(AGENT)으로 바꿀 때는 qualificationNumber와"
              + " ownerConfirmed=true가 필요하다. 이 값은 대표가 입력한 확인이며 서비스가 법적 자격을 인증하지 않는다.")
  @PatchMapping("/memberships/{membershipId}/role")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipRoleUpdateResponse changeRole(
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @Valid @RequestBody MembershipRoleUpdateRequest request,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpSession session) {
    return adminService.changeRole(
        principal,
        session,
        membershipId,
        IfMatchVersion.parse(ifMatch),
        request.role(),
        request.qualificationNumber(),
        request.ownerConfirmed());
  }

  @Operation(
      summary = "구성원의 법적 신분 기록",
      description =
          "대표 전용이다. If-Match에 소속 version을 보낸다. 대표가 확인한 법적 신분(ASSISTANT 중개보조원, NOT_ASSISTANT 중개보조원 아님, UNCONFIRMED 아직 확인하지 못함)을"
              + " 기록하며 서비스가 법적 자격을 인증하지 않는다. ASSISTANT는 역할이 DEPUTY일 때만, NOT_ASSISTANT는 역할이 AGENT일 때만 기록할 수 있고 어긋나면"
              + " 409(LEGAL_IDENTITY_ROLE_MISMATCH)이므로 역할 변경 API로 역할을 먼저 바꾼다. 대표 본인의 행은 400이고 다른 사무소 구성원은 404다."
              + " 고객에게 나가는 담당자 표시는 이 값으로만 중개보조원을 정하며 NOT_ASSISTANT와 UNCONFIRMED 값은 고객 응답에 나가지 않는다.")
  @PutMapping("/offices/{officeId}/memberships/{membershipId}/legal-identity")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipLegalIdentityResponse recordLegalIdentity(
      @PathVariable Long officeId,
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @Valid @RequestBody MembershipLegalIdentityRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return adminService.recordLegalIdentity(
        principal,
        officeId,
        membershipId,
        IfMatchVersion.parse(ifMatch),
        request.legalIdentity(),
        request.ownerConfirmed());
  }

  @Operation(summary = "접근정지", description = "If-Match에 소속 version을 보내면 변경 여부를 확인한다.")
  @PostMapping("/memberships/{membershipId}/suspend")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipResultResponse suspend(
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @Valid @RequestBody MembershipReasonRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return adminService.suspend(
        principal,
        membershipId,
        request.reason(),
        ifMatch == null ? null : IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "접근정지 해제", description = "If-Match에 소속 version을 보내면 변경 여부를 확인한다.")
  @PostMapping("/memberships/{membershipId}/reinstate")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public MembershipResultResponse reinstate(
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return adminService.reinstate(
        principal, membershipId, ifMatch == null ? null : IfMatchVersion.parse(ifMatch));
  }

  @Operation(
      summary = "소속 회수",
      description = "재인증이 필요하고 본문에 사유를 보낸다. If-Match에 소속 version을 보내면 변경 여부를 확인한다.")
  @DeleteMapping("/memberships/{membershipId}")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void revoke(
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @Valid @RequestBody MembershipReasonRequest request,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpSession session) {
    adminService.revoke(
        principal,
        session,
        membershipId,
        request.reason(),
        ifMatch == null ? null : IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "본인 소속 사무소에서 나가기", description = "유일한 대표는 409다. 계정은 유지한다.")
  @PostMapping("/memberships/me/leave")
  @RequiresAccess(AccessPermission.STAFF)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void leave(@AuthenticationPrincipal StaffPrincipal principal) {
    adminService.leave(principal);
  }
}
