package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.DirectVisitCustomersResponse;
import com.sairo.be.domain.visit.dto.response.DirectVisitRecordResponses.DirectVisitRecordResponse;
import com.sairo.be.domain.visit.service.DirectVisitRecordService;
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
@RequestMapping("/api/visit-coordinations")
@Tag(name = "VISIT", description = "조율 없이 직원이 직접 기록하는 방문")
public class DirectVisitRecordController {

  private final DirectVisitRecordService service;

  public DirectVisitRecordController(DirectVisitRecordService service) {
    this.service = service;
  }

  @Operation(
      summary = "즉석 방문 기록",
      description =
          "이미 시작했거나 끝난 방문만 24시간 안에 기록한다. 확정된 방문과 겹치면 SCHEDULE_CONFLICT로 알리고"
              + " acknowledgeOverlaps가 true일 때만 저장한다. 멱등 키는 필수다.")
  @PostMapping("/direct-records")
  @RequiresAccess(AccessPermission.STAFF)
  @ResponseStatus(HttpStatus.CREATED)
  public DirectVisitRecordResponse record(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.record(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "즉석 방문에 고객 연결",
      description = "대표 고객이 없으면 첫 고객이 대표가 되고 나머지는 함께 본 고객이 된다. 대표 고객은 바꿀 수 없다.")
  @PostMapping("/{coordinationId}/direct-record/customers")
  @RequiresAccess(AccessPermission.STAFF)
  public DirectVisitCustomersResponse attachCustomers(
      @PathVariable Long coordinationId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.attachCustomers(principal, coordinationId, IfMatchVersion.parse(ifMatch), body);
  }
}
