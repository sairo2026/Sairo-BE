package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.request.OpsConsoleRequests.OperatorRepresentativeChangeRequest;
import com.sairo.be.domain.ops.dto.response.OpsConsoleResponses.OperatorRepresentativeResponse;
import com.sairo.be.domain.ops.service.OperatorRepresentativeService;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/operators/{operatorId}/representative")
@RequiresAccess(AccessPermission.OPERATOR)
@Tag(name = "OPS", description = "운영자 계정·역할·초대와 감사 이력")
public class OperatorRepresentativeController {

  private final OperatorRepresentativeService service;

  public OperatorRepresentativeController(OperatorRepresentativeService service) {
    this.service = service;
  }

  @Operation(
      summary = "대표 권한 지정",
      description =
          "지금 활성 대표인 운영자만 5분 재인증 뒤 활성 운영자에게 대표 권한을 준다. 대상의 세션과 신뢰 기기는 끝나 다시 로그인해야 한다."
              + " 최초 지정과 복구는 마이그레이터 전용 DB 함수로만 한다.")
  @PostMapping
  public OperatorRepresentativeResponse grant(
      @PathVariable Long operatorId,
      @Valid @RequestBody OperatorRepresentativeChangeRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.grant(principal.operatorId(), operatorId, request.reason(), session);
  }

  @Operation(
      summary = "대표 권한 회수",
      description =
          "지금 활성 대표인 운영자만 5분 재인증 뒤 회수한다. 마지막 활성 대표는 회수할 수 없다(409 LAST_REPRESENTATIVE)."
              + " 대상의 세션과 신뢰 기기는 모두 끝난다.")
  @PostMapping("/revoke")
  public OperatorRepresentativeResponse revoke(
      @PathVariable Long operatorId,
      @Valid @RequestBody OperatorRepresentativeChangeRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.revoke(principal.operatorId(), operatorId, request.reason(), session);
  }
}
