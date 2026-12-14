package com.sairo.be.domain.visit.controller;

import com.sairo.be.domain.visit.dto.response.ConfirmedScheduleResponses.PublicConfirmedVisitResponse;
import com.sairo.be.domain.visit.dto.response.CustomerAvailableTimesResponse;
import com.sairo.be.domain.visit.dto.response.PublicVisitLinkResponse;
import com.sairo.be.domain.visit.service.PublicConfirmedScheduleService;
import com.sairo.be.domain.visit.service.PublicCustomerLinkQueryService;
import com.sairo.be.domain.visit.service.PublicCustomerLinkSubmitService;
import com.sairo.be.domain.visit.service.PublicCustomerTimeReuseService;
import com.sairo.be.domain.visit.service.PublicCustomerTimeReuseService.ReusableTimes;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.web.ClientRequestInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Duration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@RestController
@RequestMapping("/api/public/customer-visit-links")
@Tag(name = "RESPOND", description = "비회원 링크 응답")
public class PublicCustomerVisitLinkController {

  private static final String REUSE_COOKIE = "SAIRO_VISIT_REUSE";
  private static final String REUSE_COOKIE_PATH = "/api/public/customer-visit-links";

  private final PublicCustomerLinkQueryService queryService;
  private final PublicCustomerLinkSubmitService submitService;
  private final PublicConfirmedScheduleService confirmedService;
  private final PublicCustomerTimeReuseService reuseService;

  public PublicCustomerVisitLinkController(
      PublicCustomerLinkQueryService queryService,
      PublicCustomerLinkSubmitService submitService,
      PublicConfirmedScheduleService confirmedService,
      PublicCustomerTimeReuseService reuseService) {
    this.queryService = queryService;
    this.submitService = submitService;
    this.confirmedService = confirmedService;
    this.reuseService = reuseService;
  }

  public record ReuseRequest(String previousToken) {}

  @Operation(summary = "이전 요청의 유효한 가능 시간 미리보기", description = "두 링크의 소유 범위를 확인하며 제출은 고객이 별도로 결정한다.")
  @PostMapping("/{token}/reusable-times")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<ReusableTimes> reusableTimes(
      @PathVariable String token, @RequestBody ReuseRequest body, HttpServletRequest request) {
    ReusableTimes response =
        reuseService.preview(
            token,
            body == null ? null : body.previousToken(),
            ClientRequestInfo.from(request).ipAddress());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }

  @Operation(summary = "같은 브라우저의 이전 방문 가능 시간 미리 보기")
  @GetMapping("/{token}/reusable-times")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<ReusableTimes> browserReusableTimes(
      @PathVariable String token,
      @CookieValue(value = REUSE_COOKIE, required = false) String previousToken,
      HttpServletRequest request) {
    ReusableTimes response =
        reuseService.previewFromBrowser(
            token, previousToken, ClientRequestInfo.from(request).ipAddress());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
  }

  @Operation(
      summary = "고객 확정 일정 조회",
      description = "읽기 전용이며 마지막 방문 종료 후 24시간까지 연다. 취소·변경된 이전 버전은 재확인 안내로 대체한다.")
  @GetMapping("/{token}/confirmed")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<PublicConfirmedVisitResponse> confirmed(
      @PathVariable String token, HttpServletRequest request) {
    PublicConfirmedVisitResponse body =
        confirmedService.customer(token, ClientRequestInfo.from(request).ipAddress());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @Operation(summary = "고객용 후보 매물·수집 상태 조회", description = "상세주소와 승인자 연락처는 돌려주지 않는다. 응답은 캐시하지 않는다.")
  @GetMapping("/{token}")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<PublicVisitLinkResponse> get(
      @PathVariable String token, HttpServletRequest request) {
    PublicVisitLinkResponse body =
        queryService.get(token, ClientRequestInfo.from(request).ipAddress());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @Operation(
      summary = "고객 가능 시간 제출·수정",
      description = "제출할 때마다 응답 버전이 1 늘고 이전 버전은 보존한다. 빈 배열은 제출 취소다.")
  @PostMapping("/{token}/available-times")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<CustomerAvailableTimesResponse> submit(
      @PathVariable String token,
      @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
      @RequestBody JsonNode body,
      HttpServletRequest request) {
    CustomerAvailableTimesResponse response =
        submitService.submit(
            token, body, idempotencyKey, ClientRequestInfo.from(request).ipAddress());
    boolean hasTimes = body.has("timeSlots") && !body.get("timeSlots").isEmpty();
    ResponseCookie cookie =
        ResponseCookie.from(REUSE_COOKIE, hasTimes ? token : "")
            .httpOnly(true)
            .secure(true)
            .sameSite("Strict")
            .path(REUSE_COOKIE_PATH)
            .maxAge(hasTimes ? Duration.ofDays(7) : Duration.ZERO)
            .build();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.SET_COOKIE, cookie.toString())
        .body(response);
  }

  @PostMapping("/access/read")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<PublicVisitLinkResponse> readFromBody(
      @Valid @RequestBody PublicLinkBody<Void> body, HttpServletRequest request) {
    return get(body.token(), request);
  }

  @PostMapping("/access/confirmed/read")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<PublicConfirmedVisitResponse> confirmedFromBody(
      @Valid @RequestBody PublicLinkBody<Void> body, HttpServletRequest request) {
    return confirmed(body.token(), request);
  }

  @PostMapping("/access/reusable-times/read")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<ReusableTimes> browserReusableTimesFromBody(
      @Valid @RequestBody PublicLinkBody<Void> body,
      @CookieValue(value = REUSE_COOKIE, required = false) String previousToken,
      HttpServletRequest request) {
    return browserReusableTimes(body.token(), previousToken, request);
  }

  @PostMapping("/access/reusable-times")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<ReusableTimes> reusableTimesFromBody(
      @Valid @RequestBody PublicLinkBody<ReuseRequest> body, HttpServletRequest request) {
    return reusableTimes(body.token(), body.requiredPayload(), request);
  }

  @PostMapping("/access/available-times")
  @RequiresAccess(AccessPermission.GUEST_LINK)
  public ResponseEntity<CustomerAvailableTimesResponse> submitFromBody(
      @Valid @RequestBody PublicLinkBody<JsonNode> body,
      @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
      HttpServletRequest request) {
    return submit(body.token(), idempotencyKey, body.requiredPayload(), request);
  }
}
