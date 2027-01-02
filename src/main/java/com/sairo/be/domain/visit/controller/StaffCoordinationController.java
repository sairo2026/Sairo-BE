package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.PhoneConfirmationResponse;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.StaffCoordinationChangeResponse;
import com.sairo.be.domain.visit.dto.response.StaffCoordinationResponses.StaffCoordinationResponse;
import com.sairo.be.domain.visit.service.PhoneConfirmationService;
import com.sairo.be.domain.visit.service.StaffCoordinationService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/visit-coordinations/{coordinationId}")
@Tag(name = "VISIT", description = "전화 조율·즉시 확정·건너뛰기·대리 기록")
public class StaffCoordinationController {

  private final StaffCoordinationService coordinationService;
  private final PhoneConfirmationService confirmationService;

  public StaffCoordinationController(
      StaffCoordinationService coordinationService, PhoneConfirmationService confirmationService) {
    this.coordinationService = coordinationService;
    this.confirmationService = confirmationService;
  }

  @Operation(summary = "전화 조율 현황", description = "enabled가 false이면 아직 열리지 않은 기능이며 목록은 비어 있다.")
  @GetMapping("/staff-coordination")
  @RequiresAccess(AccessPermission.STAFF)
  public StaffCoordinationResponse view(
      @PathVariable Long coordinationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return coordinationService.view(principal, coordinationId);
  }

  @Operation(
      summary = "고객 가능 시간 대리 기록",
      description = "전화·대면·메시지로 들은 고객 가능 시간을 기록한다. 고객이 링크로 답한 시간과 비교해 나중에 들어온 것을 쓴다.")
  @PostMapping("/customer-availability")
  @RequiresAccess(AccessPermission.STAFF)
  @ResponseStatus(HttpStatus.CREATED)
  public StaffCoordinationChangeResponse recordAvailability(
      @PathVariable Long coordinationId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return coordinationService.recordAvailability(principal, coordinationId, idempotencyKey, body);
  }

  @Operation(
      summary = "전화 합의로 방문 확정·변경",
      description =
          "승인자 동의 방법과 시각이 있어야 확정한다. 승인자 조건을 벗어나는 시간은 outsideApprovedTime이 true일 때만"
              + " 허용한다. replacesScheduleItemId를 보내면 기존 예정 방문을 바꾼다.")
  @PostMapping("/phone-confirmations")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  @ResponseStatus(HttpStatus.CREATED)
  public PhoneConfirmationResponse confirm(
      @PathVariable Long coordinationId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return confirmationService.confirm(principal, coordinationId, idempotencyKey, body);
  }

  @Operation(
      summary = "후보 매물 건너뛰기",
      description = "진행 중인 신청이나 방문이 없는 매물만 건너뛴다. 남은 매물이 모두 확정이면 조율이 확정된다.")
  @PostMapping("/candidate-properties/{candidatePropertyId}/skip")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public StaffCoordinationChangeResponse skip(
      @PathVariable Long coordinationId,
      @PathVariable Long candidatePropertyId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return coordinationService.skip(
        principal, coordinationId, candidatePropertyId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(summary = "건너뛴 매물 되돌리기")
  @DeleteMapping("/candidate-properties/{candidatePropertyId}/skip")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public StaffCoordinationChangeResponse restore(
      @PathVariable Long coordinationId,
      @PathVariable Long candidatePropertyId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return coordinationService.restore(
        principal, coordinationId, candidatePropertyId, IfMatchVersion.parse(ifMatch));
  }

  @Operation(summary = "함께 볼 고객 추가", description = "같은 사무소 고객을 5명까지 더한다. 고객 링크는 대표 고객에게만 보낸다.")
  @PostMapping("/companions")
  @RequiresAccess(AccessPermission.STAFF)
  public StaffCoordinationChangeResponse addCompanion(
      @PathVariable Long coordinationId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return coordinationService.addCompanion(
        principal, coordinationId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(summary = "함께 볼 고객 빼기")
  @DeleteMapping("/companions/{customerId}")
  @RequiresAccess(AccessPermission.STAFF)
  public StaffCoordinationChangeResponse removeCompanion(
      @PathVariable Long coordinationId,
      @PathVariable Long customerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return coordinationService.removeCompanion(
        principal, coordinationId, customerId, IfMatchVersion.parse(ifMatch));
  }
}
