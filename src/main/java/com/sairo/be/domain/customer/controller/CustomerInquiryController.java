package com.sairo.be.domain.customer.controller;

import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.ContactHours;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.Inquiries;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.Inquiry;
import com.sairo.be.domain.customer.dto.response.CustomerInquiryResponses.InquiryHistory;
import com.sairo.be.domain.customer.service.CustomerInquiryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess.Feature;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresLaunchFeature;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.IfMatchVersion;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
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
@RequestMapping("/api/customers/{customerId}")
@RequiresAccess(AccessPermission.AGENT_OR_OWNER)
@Tag(name = "CUSTOMER", description = "문의별 진행 상태와 연락 가능 시간")
public class CustomerInquiryController {

  private final CustomerInquiryService service;

  public CustomerInquiryController(CustomerInquiryService service) {
    this.service = service;
  }

  @Operation(
      summary = "고객의 문의 목록",
      description = "병합된 고객의 문의까지 최근 바뀐 것부터 100건씩 준다. 더 있으면 nextCursor로 이어 읽는다.")
  @GetMapping("/inquiries")
  public Inquiries list(
      @PathVariable Long customerId,
      @RequestParam(required = false) String cursor,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.list(principal, customerId, cursor);
  }

  @Operation(
      summary = "문의 등록",
      description = "role은 DEMAND, OWNER, OCCUPANT 중 하나다. Idempotency-Key가 없으면 400이다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PostMapping("/inquiries")
  @ResponseStatus(HttpStatus.CREATED)
  public Inquiry create(
      @PathVariable Long customerId,
      @RequestHeader(value = IdempotentRequests.HEADER, required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.create(principal, customerId, idempotencyKey, body);
  }

  @Operation(summary = "문의 수정과 상태 변경", description = "If-Match에 문의 version을 보낸다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PatchMapping("/inquiries/{inquiryId}")
  public Inquiry update(
      @PathVariable Long customerId,
      @PathVariable Long inquiryId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.update(principal, customerId, inquiryId, IfMatchVersion.parse(ifMatch), body);
  }

  @Operation(summary = "문의 상태 변경 기록", description = "최근 50건이다.")
  @GetMapping("/inquiries/{inquiryId}/history")
  public InquiryHistory history(
      @PathVariable Long customerId,
      @PathVariable Long inquiryId,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.history(principal, customerId, inquiryId);
  }

  @Operation(summary = "연락 가능 시간", description = "저장한 적이 없으면 version이 0이다.")
  @GetMapping("/contact-hours")
  public ContactHours contactHours(
      @PathVariable Long customerId, @AuthenticationPrincipal StaffPrincipal principal) {
    return service.contactHours(principal, customerId);
  }

  @Operation(summary = "연락 가능 시간 저장", description = "처음 저장이면 If-Match 없이, 그 뒤에는 받은 version을 보낸다.")
  @RequiresLaunchFeature(Feature.CUSTOMER_INTAKE)
  @PutMapping("/contact-hours")
  public ContactHours saveContactHours(
      @PathVariable Long customerId,
      @RequestHeader(value = "If-Match", required = false) String ifMatch,
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal) {
    return service.saveContactHours(
        principal, customerId, ifMatch == null ? null : IfMatchVersion.parse(ifMatch), body);
  }
}
