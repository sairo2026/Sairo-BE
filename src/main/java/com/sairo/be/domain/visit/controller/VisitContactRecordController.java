package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.ContactRecordResponses.ContactRecordListResponse;
import com.sairo.be.domain.visit.dto.response.ContactRecordResponses.ContactRecordResponse;
import com.sairo.be.domain.visit.service.VisitContactRecordService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/visit-coordinations/{coordinationId}/contact-records")
@Tag(name = "VISIT", description = "긴급·현장·전화 합의 방문 연락 기록")
public class VisitContactRecordController {

  private final VisitContactRecordService service;

  public VisitContactRecordController(VisitContactRecordService service) {
    this.service = service;
  }

  @Operation(
      summary = "방문 연락 기록 등록",
      description =
          "긴급(EMERGENCY), 현장 방문(WALK_IN), 전화 합의(PHONE_AGREED)를 남긴다. 추가만 가능하며 일정은 바꾸지 않는다."
              + " outsideApprovedTime이 true면 승인자 동의 방법·시각이 필요하다. 메모에는 전화번호를 적을 수 없다.")
  @PostMapping
  @RequiresAccess(AccessPermission.STAFF)
  @ResponseStatus(HttpStatus.CREATED)
  public ContactRecordResponse record(
      @PathVariable Long coordinationId,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.record(principal, coordinationId, body);
  }

  @Operation(summary = "방문 연락 기록 목록", description = "최신순이다.")
  @GetMapping
  @RequiresAccess(AccessPermission.STAFF)
  public ContactRecordListResponse list(
      @PathVariable Long coordinationId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, coordinationId);
  }
}
