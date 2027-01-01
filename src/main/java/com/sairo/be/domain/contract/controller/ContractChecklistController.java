package com.sairo.be.domain.contract.controller;

import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.Checklist;
import com.sairo.be.domain.contract.dto.response.ContractChecklistResponses.Setting;
import com.sairo.be.domain.contract.service.ContractChecklistService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IfMatchVersion;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "CONTRACT", description = "계약")
public class ContractChecklistController {

  private static final String SETTING = "/api/offices/current/contract-checklist";
  private static final String CHECKLIST = "/api/contracts/{contractId}/checklist";

  private final ContractChecklistService service;

  public ContractChecklistController(ContractChecklistService service) {
    this.service = service;
  }

  @Operation(summary = "계약 확인 목록 설정 조회", description = "사무소가 켠 확인 항목이다. 법정 기한은 제공하지 않는다.")
  @GetMapping(SETTING)
  public Setting setting(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.setting(principal);
  }

  @Operation(
      summary = "계약 확인 목록 설정",
      description = "보낸 activeKinds가 전체를 대신한다. 항목을 꺼도 계약에 남긴 확인 기록은 지우지 않는다.")
  @PutMapping(SETTING)
  @RequiresAccess(AccessPermission.OWNER)
  public Setting updateSetting(
      @RequestBody JsonNode body, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.updateSetting(principal, body);
  }

  @Operation(summary = "계약의 확인 목록 조회", description = "사무소가 켠 항목만 돌려준다. 업무나 알림을 만들지 않는다.")
  @GetMapping(CHECKLIST)
  public Checklist checklist(
      @PathVariable Long contractId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.checklist(principal, contractId);
  }

  @Operation(
      summary = "계약 확인 항목 표시",
      description = "직원이 확인했다고 표시한 기록이다. If-Match에 그 항목의 version을 보낸다. 처음은 1이다.")
  @PutMapping(CHECKLIST + "/{kind}")
  public Checklist record(
      @PathVariable Long contractId,
      @PathVariable String kind,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.record(principal, contractId, kind, IfMatchVersion.parse(ifMatch), body);
  }
}
