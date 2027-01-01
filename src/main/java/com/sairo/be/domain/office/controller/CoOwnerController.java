package com.sairo.be.domain.office.controller;

import com.sairo.be.domain.office.dto.request.CoOwnerRequest;
import com.sairo.be.domain.office.dto.response.CoOwnerResponses.CoOwnerItem;
import com.sairo.be.domain.office.dto.response.CoOwnerResponses.CoOwnerList;
import com.sairo.be.domain.office.service.CoOwnerService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/offices/current/co-owners")
@Tag(name = "MEMBER", description = "구성원 목록, 고용명부, 대표 이전")
public class CoOwnerController {

  private final CoOwnerService service;

  public CoOwnerController(CoOwnerService service) {
    this.service = service;
  }

  @Operation(summary = "공동 대표 목록과 내 권한", description = "기능이 꺼져 있으면 enabled=false와 빈 목록을 돌려준다.")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public CoOwnerList list(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal);
  }

  @Operation(
      summary = "공동 대표 지정 또는 권한 변경",
      description =
          "주 대표만 부르고 재인증이 필요하다. 이미 공동 대표면 If-Match에 현재 version을 보내고, 새로 지정할 때는 보내지"
              + " 않는다. 공동 대표가 아닌데 If-Match가 있으면 409다.")
  @PutMapping("/{membershipId}")
  @RequiresAccess(AccessPermission.OWNER)
  public CoOwnerItem grant(
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @Valid @RequestBody CoOwnerRequest request,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpSession session) {
    return service.grant(principal, session, membershipId, ifMatch, request.permissions());
  }

  @Operation(summary = "공동 대표 권한 정지", description = "주 대표만 부른다. 다음 요청부터 바로 막힌다.")
  @PostMapping("/{membershipId}/suspend")
  @RequiresAccess(AccessPermission.OWNER)
  public CoOwnerItem suspend(
      @PathVariable Long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.suspend(principal, membershipId);
  }

  @Operation(
      summary = "공동 대표 권한 정지 해제",
      description = "주 대표만 부르고 재인증이 필요하다. If-Match에 현재 version을 보낸다.")
  @PostMapping("/{membershipId}/resume")
  @RequiresAccess(AccessPermission.OWNER)
  public CoOwnerItem resume(
      @PathVariable Long membershipId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal,
      HttpSession session) {
    return service.resume(principal, session, membershipId, ifMatch);
  }

  @Operation(summary = "공동 대표 해제", description = "주 대표만 부른다. 이미 공동 대표가 아니어도 204다.")
  @DeleteMapping("/{membershipId}")
  @RequiresAccess(AccessPermission.OWNER)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void end(
      @PathVariable Long membershipId, @AuthenticationPrincipal StaffPrincipal principal) {
    service.end(principal, membershipId);
  }
}
