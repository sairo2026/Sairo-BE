package com.sairo.be.domain.task.controller;

import com.sairo.be.domain.task.dto.response.QuickRecordResponses.CustomerDefaults;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.PendingList;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.QuickCustomer;
import com.sairo.be.domain.task.dto.response.QuickRecordResponses.QuickProperty;
import com.sairo.be.domain.task.service.QuickRecordService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/quick-records")
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "QUICK_RECORD", description = "전화 중 빠른 저장과 정리할 기록")
public class QuickRecordController {

  private final QuickRecordService service;

  public QuickRecordController(QuickRecordService service) {
    this.service = service;
  }

  @Operation(summary = "고객 빠른 저장 수집 안내값 조회", description = "사무소가 정하지 않았으면 configured가 false다.")
  @GetMapping("/customer-defaults")
  public CustomerDefaults customerDefaults(@AuthenticationPrincipal StaffPrincipal principal) {
    return service.customerDefaults(principal);
  }

  @Operation(
      summary = "고객 빠른 저장 수집 안내값 설정",
      description = "대표만 정한다. 처음 만들 때는 If-Match를 보내지 않고 고칠 때는 현재 version을 보낸다.")
  @PutMapping("/customer-defaults")
  @RequiresAccess(AccessPermission.OWNER)
  public CustomerDefaults changeCustomerDefaults(
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.changeCustomerDefaults(
        principal, ifMatch == null ? null : IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(
      summary = "고객 빠른 저장",
      description =
          "name이나 phone 중 하나만 있어도 저장한다. 수집 안내값을 생략하면 사무소가 정한 값으로 채우고, 정한 값이 없으면 빠진 항목마다 400이다."
              + " 같은 번호의 기존 고객은 samePhoneCustomers로 알려 주며 합치지 않는다. Idempotency-Key가 없으면 400이다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/customers")
  @ResponseStatus(HttpStatus.CREATED)
  public QuickCustomer createCustomer(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.createCustomer(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "매물 빠른 저장",
      description =
          "name만 필수다. categoryId가 없으면 미분류로 두고 항상 임시저장한다. 미분류 매물은 카테고리를 고르기 전에는 활성으로 바꿀 수 없다."
              + " Idempotency-Key가 없으면 400이다.")
  @PostMapping("/properties")
  @ResponseStatus(HttpStatus.CREATED)
  public QuickProperty createProperty(
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.createProperty(principal, idempotencyKey, body);
  }

  @Operation(
      summary = "정리할 기록",
      description = "최근 90일의 빠른 저장 기록을 새 것부터 돌려준다. mine이 true면 내가 저장한 것만 본다. size는 25, 50, 100이다.")
  @GetMapping
  public ResponseEntity<PendingList> pending(
      @RequestParam(required = false) Boolean mine,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer size,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            service.pending(
                principal, Boolean.TRUE.equals(mine), cursor, PageQuery.of(null, size).size()));
  }

  @Operation(summary = "정리할 기록 완료", description = "이미 완료한 기록에 다시 보내도 204다.")
  @PostMapping("/{quickRecordId}/complete")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void complete(
      @PathVariable Long quickRecordId, @AuthenticationPrincipal StaffPrincipal principal) {
    service.complete(principal, quickRecordId);
  }
}
