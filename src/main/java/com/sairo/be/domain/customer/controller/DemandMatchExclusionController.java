package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.DemandMatchExclusionResponses.History;
import com.sairo.be.domain.customer.dto.response.DemandMatchExclusionResponses.State;
import com.sairo.be.domain.customer.service.DemandMatchExclusionService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/demand-conditions/{conditionId}/excluded-properties")
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "CUSTOMER", description = "소유·점유 관계, 관심 매물, 희망조건")
public class DemandMatchExclusionController {

  private final DemandMatchExclusionService exclusionService;

  public DemandMatchExclusionController(DemandMatchExclusionService exclusionService) {
    this.exclusionService = exclusionService;
  }

  @Operation(
      summary = "희망조건 추천에서 매물 빼기",
      description = "이미 뺀 매물이면 처음 기록을 그대로 돌려준다. 추천 표시만 바꾸며 다른 업무는 만들지 않는다.")
  @PutMapping("/{propertyId}")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public State exclude(
      @PathVariable Long conditionId,
      @PathVariable Long propertyId,
      @RequestBody(required = false) JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return exclusionService.exclude(principal, conditionId, propertyId, body);
  }

  @Operation(summary = "추천에서 뺀 매물 되돌리기", description = "빼지 않은 매물이어도 같은 응답을 준다.")
  @DeleteMapping("/{propertyId}")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  public State restore(
      @PathVariable Long conditionId,
      @PathVariable Long propertyId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return exclusionService.restore(principal, conditionId, propertyId);
  }

  @Operation(summary = "추천에서 빼고 되돌린 이력", description = "최근에 뺀 것부터다. restoredAt이 null이면 지금 빠져 있다.")
  @GetMapping
  public History history(
      @PathVariable Long conditionId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return exclusionService.history(principal, conditionId, PageQuery.of(page, size));
  }
}
