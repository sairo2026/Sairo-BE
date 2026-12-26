package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.dto.request.OpsLiveBillingRequests.LiveBillingCloseRequest;
import com.sairo.be.domain.ops.dto.request.OpsLiveBillingRequests.LiveBillingOpenRequest;
import com.sairo.be.domain.ops.service.OpsLiveBillingService;
import com.sairo.be.domain.ops.service.OpsLiveBillingService.LiveBillingOffice;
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
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/billing/live-billing-offices")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole(OperatorRole.BILLING)
@Tag(name = "OPS", description = "사무소 단위 실결제 개방")
public class OpsLiveBillingController {

  private final OpsLiveBillingService service;

  public OpsLiveBillingController(OpsLiveBillingService service) {
    this.service = service;
  }

  @Operation(
      summary = "실결제 개방 사무소 목록",
      description =
          "운영자가 지금 열어 둔 사무소다. 환경 허용 목록으로 열린 사무소는 포함하지 않으며 개별 상태 조회에서 allowedByEnvironment로 구분한다.")
  @GetMapping
  public List<LiveBillingOffice> openOffices() {
    return service.list();
  }

  @Operation(
      summary = "사무소 실결제 개방 상태",
      description = "개방 여부, 환경 허용 여부, 첫 결제 완료 여부와 마지막 개방·닫기 이력을 돌려준다. 없는 사무소는 404다.")
  @GetMapping("/{officeId}")
  public LiveBillingOffice status(@PathVariable Long officeId) {
    return service.get(officeId);
  }

  @Operation(
      summary = "사무소 실결제 개방",
      description =
          "5분 안의 재인증이 필요하다. 열면 그 사무소만 카드 등록과 수동 결제가 가능해지고, 전체 개방 전에는 그 사무소의 갱신·재시도·연체 전이·결제 예정 안내 배치도 돈다. 체험 종료 뒤 첫 자동 청구는 열어도 전체 개방 전에는 나가지 않는다. 이미 열린 사무소와 폐업 사무소는"
              + " 409다.")
  @PostMapping("/{officeId}/open")
  public LiveBillingOffice open(
      @PathVariable Long officeId,
      @Valid @RequestBody LiveBillingOpenRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.open(principal.operatorId(), officeId, request, session);
  }

  @Operation(
      summary = "사무소 실결제 닫기",
      description =
          "5분 안의 재인증이 필요하다. 열려 있지 않은 사무소는 409다. 첫 결제를 마친 사무소는 연체 시 수동 재시도 결제와 카드 재등록이 막힐 수 있어"
              + " confirmOpenPaidSubscription을 true로 보내야 하며 없으면 409(LIVE_BILLING_CLOSE_CONFIRMATION_REQUIRED)다."
              + " 환경 허용 목록으로 열린 사무소는 이 API로 닫히지 않는다.")
  @PostMapping("/{officeId}/close")
  public LiveBillingOffice close(
      @PathVariable Long officeId,
      @Valid @RequestBody LiveBillingCloseRequest request,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    return service.close(principal.operatorId(), officeId, request, session);
  }
}
