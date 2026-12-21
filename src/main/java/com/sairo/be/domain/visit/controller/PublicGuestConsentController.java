package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.GuestConsentResponses.Change;
import com.sairo.be.domain.visit.dto.response.GuestConsentResponses.Status;
import com.sairo.be.domain.visit.service.GuestConsentService;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.web.ClientRequestInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/public/customer-visit-links")
@Tag(name = "RESPOND", description = "비회원 고객 선택 동의")
public class PublicGuestConsentController {

  private final GuestConsentService consents;

  public PublicGuestConsentController(GuestConsentService consents) {
    this.consents = consents;
  }

  @Operation(
      summary = "비회원 고객 선택 동의 상태 조회",
      description = "로그인 없이 링크 토큰으로 조회한다. 만료된 링크도 조회할 수 있고 폐기된 링크는 404다.")
  @GetMapping("/{token}/consents")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<Status> status(@PathVariable String token, HttpServletRequest request) {
    return noStore(consents.status(token, ClientRequestInfo.from(request).ipAddress()));
  }

  @Operation(
      summary = "비회원 고객 선택 동의 기록",
      description =
          "이메일 인증 동의만 기록한다. 안내 버전이나 문구 버전이 현재와 다르면 409, 기능이 꺼져 있으면 403, 만료되거나 폐기된 링크는 404다.")
  @PostMapping("/{token}/consents")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<Change> record(
      @PathVariable String token, @RequestBody JsonNode body, HttpServletRequest request) {
    return noStore(consents.record(token, body, ClientRequestInfo.from(request).ipAddress()));
  }

  @Operation(
      summary = "비회원 고객 선택 동의 철회",
      description =
          "로그인 없이 철회한다. 이메일 인증 철회는 대기 중인 인증번호를 폐기하고, 기본 방문 선호 철회는 저장된 선호 값을 즉시 지운다. 이미 철회했거나 동의한 적이"
              + " 없으면 changed가 false다.")
  @PostMapping("/{token}/consents/withdrawals")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<Change> withdraw(
      @PathVariable String token, @RequestBody JsonNode body, HttpServletRequest request) {
    return noStore(consents.withdraw(token, body, ClientRequestInfo.from(request).ipAddress()));
  }

  @PostMapping("/access/consents/read")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<Status> statusFromBody(
      @Valid @RequestBody PublicLinkBody<Void> body, HttpServletRequest request) {
    return status(body.token(), request);
  }

  @PostMapping("/access/consents")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<Change> recordFromBody(
      @Valid @RequestBody PublicLinkBody<JsonNode> body, HttpServletRequest request) {
    return record(body.token(), body.requiredPayload(), request);
  }

  @PostMapping("/access/consents/withdrawals")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<Change> withdrawFromBody(
      @Valid @RequestBody PublicLinkBody<JsonNode> body, HttpServletRequest request) {
    return withdraw(body.token(), body.requiredPayload(), request);
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
