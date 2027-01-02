package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.response.OpsOfficeUsageResponses.OfficeUsageResponse;
import com.sairo.be.domain.ops.service.OpsOfficeUsageService;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/office-usage")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole({
  OperatorRole.SECURITY_ADMIN,
  OperatorRole.REVIEW,
  OperatorRole.SUPPORT,
  OperatorRole.BILLING,
  OperatorRole.MIGRATION,
  OperatorRole.PRIVACY,
  OperatorRole.OPS
})
@Tag(name = "OPS", description = "사무소 사용량")
public class OpsOfficeUsageController {

  private final OpsOfficeUsageService service;

  public OpsOfficeUsageController(OpsOfficeUsageService service) {
    this.service = service;
  }

  @Operation(
      summary = "사무소 사용량 목록",
      description =
          "정한 값에 가까운 사무소부터 준다. warningOnly=true면 가깝거나 넘은 사무소만 준다. 저장 건수는 하루 한 번 센 값이고, 동시에 쓰는 인원은"
              + " 정한 값에 닿을 수 있는 사무소만 조회할 때 센다. 기능이 꺼져 있으면 403 FEATURE_NOT_OPEN이다.")
  @GetMapping
  public PageResponse<OfficeUsageResponse> offices(
      @RequestParam(defaultValue = "false") boolean warningOnly,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size) {
    return service.offices(warningOnly, PageQuery.of(page, size));
  }

  @Operation(
      summary = "사무소 한 곳의 사용량",
      description =
          "저장 건수는 하루 한 번 센 값이다. 동시에 쓰는 인원은 최근 10분 안에 요청을 보낸 승인된 구성원의 수이며 누구인지는 주지 않는다. 기능이 꺼져"
              + " 있으면 403 FEATURE_NOT_OPEN이다.")
  @GetMapping("/{officeId}")
  public OfficeUsageResponse office(@PathVariable Long officeId) {
    return service.office(officeId);
  }
}
