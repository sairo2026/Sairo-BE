package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.MatchingCustomerSliceResponse;
import com.sairo.be.domain.customer.dto.response.MatchingPropertySliceResponse;
import com.sairo.be.domain.customer.service.DemandMatchService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api")
@Tag(name = "CUSTOMER", description = "소유·점유 관계, 관심 매물, 희망조건")
public class DemandMatchController {

  private final DemandMatchService matchService;

  public DemandMatchController(DemandMatchService matchService) {
    this.matchService = matchService;
  }

  @Operation(
      summary = "희망조건에 맞는 매물",
      description =
          "거래 가능한 활성 매물을 최근 수정 순으로 맞는 이유와 함께 돌려준다. 값이 없어 판단할 수 없는 조건은 CHECK로 표시한다. 대표가 아니면 담당하는 고객의"
              + " 희망조건만 찾을 수 있고 아니면 404이다. hasNext가 참이면 items가 size보다 적어도 nextCursor로 이어서 찾는다."
              + " 추천에서 뺀 짝은 includeExcluded가 참일 때만 excluded 표시와 함께 나온다.")
  @GetMapping("/demand-conditions/{conditionId}/matching-properties")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public MatchingPropertySliceResponse matchingProperties(
      @PathVariable Long conditionId,
      @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String cursor,
      @RequestParam(defaultValue = "false") boolean includeExcluded,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return matchService.properties(principal, conditionId, size, cursor, includeExcluded);
  }

  @Operation(
      summary = "매물에 맞는 희망 고객",
      description =
          "최근 등록한 희망조건 순으로 고객과 맞는 이유를 돌려준다. 병합된 고객은 대표 고객으로 나오고 보관한 고객은 빠진다. 대표가 아니면 담당하지 않는 고객은 고객"
              + " 번호, 이름, 전화번호만 한 번씩 나온다. hasNext가 참이면 items가 size보다 적어도 nextCursor로 이어서 찾는다."
              + " 추천에서 뺀 짝은 includeExcluded가 참일 때만 excluded 표시와 함께 나오고, 담당하지 않는 고객의 뺀 짝은 나오지"
              + " 않는다.")
  @GetMapping("/properties/{propertyId}/matching-customers")
  @RequiresAccess(AccessPermission.AGENT_OR_OWNER)
  public MatchingCustomerSliceResponse matchingCustomers(
      @PathVariable Long propertyId,
      @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String cursor,
      @RequestParam(defaultValue = "false") boolean includeExcluded,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return matchService.customers(principal, propertyId, size, cursor, includeExcluded);
  }
}
