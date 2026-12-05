package com.sairo.be.domain.billing.controller;

import com.sairo.be.domain.billing.service.FlatRateContractService;
import com.sairo.be.domain.billing.service.FlatRateContractService.ConfirmRequest;
import com.sairo.be.domain.billing.service.FlatRateContractService.Contract;
import com.sairo.be.domain.billing.service.FlatRateContractService.ContractStatus;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.support.IdempotentRequests;
import io.swagger.v3.oas.annotations.Operation;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RequiresAccess(AccessPermission.OWNER)
@RestController
@RequestMapping("/api/subscriptions/flat-rate-contract")
public class FlatRateContractController {

  private final FlatRateContractService contracts;

  public FlatRateContractController(FlatRateContractService contracts) {
    this.contracts = contracts;
  }

  @Operation(summary = "출시 이용권 이후 또는 일반 사무소 첫 유료 정액 계약의 확정 내용과 기록 조회")
  @GetMapping
  public ResponseEntity<ContractStatus> current(
      @AuthenticationPrincipal StaffPrincipal owner, @RequestParam(required = false) UUID quoteId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(contracts.status(owner, quoteId));
  }

  @Operation(
      summary = "대표의 유료 정액 계약 명시 확정 기록",
      description = "견적 수락과 별도로 금액·부가세·정원·약관·첫 청구 가능일·확정 문구 해시를 다시 확인한다. 청구서·결제·결제수단 사용을 시작하지 않는다.")
  @PostMapping
  public ResponseEntity<Contract> confirm(
      @AuthenticationPrincipal StaffPrincipal owner,
      @RequestHeader(name = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody ConfirmRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(contracts.confirm(owner, request, idempotencyKey));
  }
}
