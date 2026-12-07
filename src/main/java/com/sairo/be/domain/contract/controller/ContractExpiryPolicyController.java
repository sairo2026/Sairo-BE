package com.sairo.be.domain.contract.controller;

import com.sairo.be.domain.contract.dto.response.ExpiryNoticePolicyResponse;
import com.sairo.be.domain.contract.service.ContractExpiryPolicyService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/offices/current/expiry-notice-policy")
@Tag(name = "CONTRACT", description = "계약 관리")
public class ContractExpiryPolicyController {

  private final ContractExpiryPolicyService service;

  public ContractExpiryPolicyController(ContractExpiryPolicyService service) {
    this.service = service;
  }

  @Operation(summary = "임대 만기 알림 기간 조회")
  @GetMapping
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public ExpiryNoticePolicyResponse get(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.get(principal);
  }

  @Operation(
      summary = "임대 만기 알림 기간 설정",
      description =
          "leadDays는 만기까지 남은 일수(1~365, 최대 6개)다. 보낸 배열이 전체를 대체하고 null이면 기본 90, 30, 7일로 돌아간다.")
  @PutMapping
  @RequiresAccess(AccessPermission.OWNER)
  public ExpiryNoticePolicyResponse update(
      @RequestBody JsonNode body, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.update(principal, body);
  }
}
