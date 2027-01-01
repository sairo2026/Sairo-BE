package com.sairo.be.domain.legal.controller;

import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Change;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.ConsentAccess;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.ConsentDisplay;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.ConsentDisplayChange;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.ConsentHistory;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Events;
import com.sairo.be.domain.legal.dto.response.SubprocessingConsentResponses.Status;
import com.sairo.be.domain.legal.service.OfficeSubprocessingConsentService;
import com.sairo.be.global.port.CoOwnerAuthority;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.CoOwnerAllowed;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/offices/current/subprocessing-consent")
@Tag(name = "LEGAL", description = "법적 고지·권리 요청")
public class OfficeSubprocessingConsentController {

  @Schema(description = "생략 시 구버전 호환, display는 동의 화면, access는 가져오기 화면용 상태")
  public enum StatusView {
    legacy,
    display,
    access
  }

  @Schema(description = "생략 시 구버전 호환, display는 표시 필드만 제공")
  public enum ConsentView {
    legacy,
    display
  }

  private final OfficeSubprocessingConsentService service;

  public OfficeSubprocessingConsentController(OfficeSubprocessingConsentService service) {
    this.service = service;
  }

  @Operation(
      summary = "사무소 재위탁 동의 상태 조회",
      description =
          "목적별 동의 상태와 동의 기준 문서(처리위탁 안내·수탁사 목록)의 버전·본문을 돌려준다. 대표가 아닌 구성원은 상태만 보고 동의자 이름은 보지 못한다.")
  @GetMapping
  @RequiresAccess(AccessPermission.STAFF)
  @ApiResponse(
      responseCode = "200",
      description = "요청한 화면용 응답",
      content =
          @Content(
              mediaType = "application/json",
              schema = @Schema(anyOf = {Status.class, ConsentAccess.class, ConsentDisplay.class})))
  public ResponseEntity<Object> status(
      @AuthenticationPrincipal StaffPrincipal principal,
      @RequestParam(defaultValue = "legacy") StatusView view) {
    Object response =
        switch (view) {
          case access -> service.access(principal);
          case display -> ConsentDisplay.of(service.status(principal));
          case legacy -> service.status(principal);
        };
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }

  @Operation(
      summary = "사무소 재위탁 동의 기록",
      description =
          "대표만 할 수 있다. 화면이 보여 준 처리위탁 안내·수탁사 목록·문구 버전이 현재 요구 버전과 다르면 409 VERSION_CONFLICT다. 기능이 닫혀"
              + " 있으면 403 FEATURE_NOT_OPEN이다. 이미 같은 상태면 새 기록 없이 changed=false로 200을 돌려준다.")
  @PostMapping
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.CONSENT)
  @ApiResponse(
      responseCode = "200",
      description = "요청한 화면용 응답",
      content =
          @Content(
              mediaType = "application/json",
              schema = @Schema(anyOf = {Change.class, ConsentDisplayChange.class})))
  public ResponseEntity<Object> record(
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal,
      @RequestParam(defaultValue = "legacy") ConsentView view) {
    Change result = service.record(principal, body);
    Object response = view == ConsentView.display ? ConsentDisplayChange.of(result) : result;
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }

  @Operation(
      summary = "사무소 재위탁 동의 철회",
      description = "대표만 할 수 있다. 동의 상태가 아닌 목적은 건너뛰고 200으로 돌려준다. 철회 뒤 새 인증번호 메일 발송이 서버에서 막힌다.")
  @PostMapping("/withdrawals")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.CONSENT)
  @ApiResponse(
      responseCode = "200",
      description = "요청한 화면용 응답",
      content =
          @Content(
              mediaType = "application/json",
              schema = @Schema(anyOf = {Change.class, ConsentDisplayChange.class})))
  public ResponseEntity<Object> withdraw(
      @RequestBody JsonNode body,
      @AuthenticationPrincipal StaffPrincipal principal,
      @RequestParam(defaultValue = "legacy") ConsentView view) {
    Change result = service.withdraw(principal, body);
    Object response = view == ConsentView.display ? ConsentDisplayChange.of(result) : result;
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }

  @Operation(summary = "사무소 재위탁 동의·철회 이력 조회", description = "대표만 볼 수 있다. 최신 200건을 최근 순으로 돌려준다.")
  @GetMapping("/events")
  @RequiresAccess(AccessPermission.OWNER)
  @CoOwnerAllowed(CoOwnerAuthority.Permission.CONSENT)
  @ApiResponse(
      responseCode = "200",
      description = "요청한 화면용 응답",
      content =
          @Content(
              mediaType = "application/json",
              schema = @Schema(anyOf = {Events.class, ConsentHistory.class})))
  public ResponseEntity<Object> events(
      @AuthenticationPrincipal StaffPrincipal principal,
      @RequestParam(defaultValue = "legacy") ConsentView view) {
    Events result = service.events(principal);
    Object response = view == ConsentView.display ? ConsentHistory.of(result) : result;
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }
}
