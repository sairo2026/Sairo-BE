package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.RecordChangeResponse;
import com.sairo.be.domain.task.service.RecordChangeService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@Tag(name = "WORK", description = "고객·매물 수정 이력")
public class RecordChangeController {

  private final RecordChangeService service;

  public RecordChangeController(RecordChangeService service) {
    this.service = service;
  }

  @Operation(
      summary = "고객·매물 수정 이력",
      description =
          "targetType은 CUSTOMER, PROPERTY다. 누가 언제 어느 항목을 바꿨는지 최근 것부터 돌려준다. 이전 값과 새 값은 저장하지 않는다. 병합된"
              + " 고객은 최종 고객의 이력을 함께 돌려준다.")
  @GetMapping("/api/work/changes")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public RecordChangeResponse changes(
      @RequestParam String targetType,
      @RequestParam Long targetId,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.changes(principal, targetType, targetId, cursor, size);
  }
}
