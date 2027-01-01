package com.sairo.be.domain.office.controller;

import com.sairo.be.domain.office.dto.response.OfficeInvitationResponses.OfficeInvitationItem;
import com.sairo.be.domain.office.dto.response.OfficeInvitationResponses.OfficeInvitationList;
import com.sairo.be.domain.office.service.MembershipInvitationService;
import com.sairo.be.global.port.CoOwnerAuthority;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.CoOwnerAllowed;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/offices/current/invitations")
@Tag(name = "MEMBER", description = "구성원 목록, 고용명부, 대표 이전")
public class OfficeInvitationController {

  private final MembershipInvitationService service;

  public OfficeInvitationController(MembershipInvitationService service) {
    this.service = service;
  }

  @Operation(
      summary = "보낸 직원 초대 목록",
      description = "대표가 적은 주소와 진행 상태를 마지막으로 보낸 순서로 준다. 상대가 가입했는지는 드러내지 않는다. 기능이 꺼져 있으면 404다.")
  @GetMapping
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public OfficeInvitationList list(
      @RequestParam(required = false) String before,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, before, size);
  }

  @Operation(summary = "보낸 직원 초대 취소", description = "상대가 누구든 같은 응답이다. 이미 취소한 초대도 200이다.")
  @PostMapping("/{invitationId}/cancel")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.STAFF)
  public OfficeInvitationItem cancel(
      @PathVariable Long invitationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.cancel(principal, invitationId);
  }
}
