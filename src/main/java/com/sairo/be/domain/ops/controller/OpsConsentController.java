package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.response.OpsConsentStatus;
import com.sairo.be.domain.ops.service.OpsConsentService;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.OPERATOR)
public class OpsConsentController {
  private final OpsConsentService service;

  public OpsConsentController(OpsConsentService service) {
    this.service = service;
  }

  @Operation(
      summary = "사무소 재위탁 동의 상태 조회",
      description = "필수 서비스 운영과 선택 이메일 인증의 최근 동의와 철회를 구분한다. 조회 오류는 미동의로 해석하지 않는다.")
  @ApiResponse(responseCode = "200", description = "현재 고지와 목적별 동의 상태")
  @ApiResponse(responseCode = "503", description = "적용 고지 확인 불가")
  @GetMapping("/api/ops/offices/{officeId}/subprocessing-consent")
  @RequiresOperatorRole({
    OperatorRole.SECURITY_ADMIN,
    OperatorRole.REVIEW,
    OperatorRole.SUPPORT,
    OperatorRole.BILLING,
    OperatorRole.MIGRATION,
    OperatorRole.PRIVACY,
    OperatorRole.OPS
  })
  public ResponseEntity<OpsConsentStatus> status(
      @AuthenticationPrincipal OperatorPrincipal operator, @PathVariable Long officeId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.status(operator, officeId));
  }
}
