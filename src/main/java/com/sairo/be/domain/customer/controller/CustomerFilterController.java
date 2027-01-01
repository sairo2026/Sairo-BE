package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.CustomerFilterResponse;
import com.sairo.be.domain.customer.service.CustomerFilterService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "CUSTOMER", description = "담당자와 희망 조건으로 고객 찾기")
public class CustomerFilterController {

  private final CustomerFilterService service;

  public CustomerFilterController(CustomerFilterService service) {
    this.service = service;
  }

  @Schema(name = "CustomerFilterCriteria")
  public record FilterCriteria(
      Long managingMembershipId,
      String role,
      String dealType,
      Long categoryId,
      String region,
      Long budgetMin,
      Long budgetMax,
      String keyword,
      Boolean archived) {
    @Override
    public String toString() {
      return "FilterCriteria[redacted]";
    }
  }

  @Schema(name = "CustomerFilterRequest")
  public record FilterRequest(
      @NotNull FilterCriteria criteria,
      @Schema(
              nullable = true,
              allowableValues = {
                "updatedAt,desc",
                "updatedAt,asc",
                "createdAt,desc",
                "createdAt,asc"
              })
          String sort,
      String cursor,
      Integer size) {}

  @Operation(
      summary = "담당자·희망 조건으로 고객 찾기",
      description =
          "sort를 빼면 최근 수정 순이고, 정렬을 바꾸면 이전 cursor는 쓸 수 없다. 예산은 dealType과 함께 보낸다."
              + " 한 번에 정해진 수의 고객까지만 훑으며 size를 못 채우면 partial이 true다. 이때 nextCursor로 이어 찾는다."
              + " 전체 건수는 주지 않는다.")
  @PostMapping("/api/customers/filter")
  public ResponseEntity<CustomerFilterResponse> filter(
      @Valid @RequestBody FilterRequest request,
      @AuthenticationPrincipal StaffPrincipal principal) {
    FilterCriteria criteria = request.criteria();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            service.filter(
                principal,
                new CustomerFilterService.Criteria(
                    criteria.managingMembershipId(),
                    criteria.role(),
                    criteria.dealType(),
                    criteria.categoryId(),
                    criteria.region(),
                    criteria.budgetMin(),
                    criteria.budgetMax(),
                    criteria.keyword(),
                    Boolean.TRUE.equals(criteria.archived())),
                request.sort(),
                request.cursor(),
                PageQuery.of(null, request.size()).size()));
  }
}
