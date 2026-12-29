package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.request.OpsInternalTestRequests.InternalTestAnnotationRequest;
import com.sairo.be.domain.ops.dto.request.OpsInternalTestRequests.InternalTestOfficeRequest;
import com.sairo.be.domain.ops.service.OpsInternalTestService;
import com.sairo.be.domain.ops.service.OpsInternalTestService.Annotation;
import com.sairo.be.domain.ops.service.OpsInternalTestService.OfficeClassification;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/billing")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole(OperatorRole.BILLING)
@Tag(name = "OPS", description = "내부 시험 사무소 분류와 거래 주석")
public class OpsInternalTestController {

  private final OpsInternalTestService service;

  public OpsInternalTestController(OpsInternalTestService service) {
    this.service = service;
  }

  @Operation(
      summary = "내부 시험 사무소 목록",
      description = "지금 내부 시험으로 분류된 사무소다. 실청구 허용 목록과 별개이며 지표 분리와 자동 청구·안내 대상 제외에 쓴다.")
  @GetMapping("/internal-test-offices")
  public List<OfficeClassification> internalTestOffices() {
    return service.list();
  }

  @Operation(
      summary = "내부 시험 사무소로 분류",
      description = "5분 안의 재인증이 필요하다. 이미 분류됐거나 결과를 확인 중인 결제·환불이 있으면 409다. 분류 이력은 지우거나 고칠 수 없다.")
  @PostMapping("/internal-test-offices/{officeId}/classify")
  public OfficeClassification classify(
      @PathVariable Long officeId,
      @Valid @RequestBody InternalTestOfficeRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.classify(principal.operatorId(), officeId, request, session);
  }

  @Operation(
      summary = "내부 시험 사무소 분류 해제",
      description =
          "5분 안의 재인증이 필요하다. 분류되지 않았거나 결과를 확인 중인 결제·환불이 있으면 409다. 해제하면 자동 청구·안내 대상에 다시 들어간다.")
  @PostMapping("/internal-test-offices/{officeId}/release")
  public OfficeClassification release(
      @PathVariable Long officeId,
      @Valid @RequestBody InternalTestOfficeRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.release(principal.operatorId(), officeId, request, session);
  }

  @Operation(
      summary = "내부 시험 거래 주석",
      description =
          "내부 시험으로 분류된 사무소의 청구서 또는 환불에 설명을 덧붙인다. 원장과 환불 행은 바꾸지 않고 원래 사유도 그대로 둔다. 분류되지 않은 사무소의 거래는"
              + " 409다.")
  @PostMapping("/internal-test-annotations")
  @ResponseStatus(HttpStatus.CREATED)
  public Annotation annotate(
      @Valid @RequestBody InternalTestAnnotationRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.annotate(principal.operatorId(), request, session);
  }
}
