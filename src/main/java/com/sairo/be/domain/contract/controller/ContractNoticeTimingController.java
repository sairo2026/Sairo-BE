package com.sairo.be.domain.contract.controller;

import com.sairo.be.domain.contract.dto.response.ContractNoticeTimingResponse;
import com.sairo.be.domain.contract.service.ContractNoticeTimingService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/offices/current/contract-notice-timings")
@Tag(name = "CONTRACT", description = "계약 관리")
public class ContractNoticeTimingController {

  private final ContractNoticeTimingService service;

  public ContractNoticeTimingController(ContractNoticeTimingService service) {
    this.service = service;
  }

  @Operation(summary = "계약 후속 알림 시점 조회", description = "편의 알림의 시점과 설정으로 바꿀 수 없는 법정 기한을 나눠 돌려준다.")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ContractNoticeTimingResponse get(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.get(principal);
  }

  @Operation(
      summary = "계약 후속 알림 시점 설정",
      description =
          "leadDays는 예정일까지 남은 일수다. 보낸 배열이 전체를 대체하고 null이면 기본값으로 돌아간다. 이미 지나간 단계는"
              + " 다시 보내지 않는다. 법정 기한은 바꿀 수 없다.")
  @PutMapping("/{kind}")
  @RequiresAccess(AccessPermission.OWNER)
  public ContractNoticeTimingResponse update(
      @PathVariable String kind,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.update(principal, kind, body);
  }
}
