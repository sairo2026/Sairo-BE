package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.ops.service.OperatorTrustedDeviceService;
import com.sairo.be.domain.ops.service.OperatorTrustedDeviceService.Credential;
import com.sairo.be.domain.ops.service.OperatorTrustedDeviceService.Item;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorSessionManager;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.OperatorTrustedDeviceState;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/ops/auth")
public class OperatorTrustedDeviceController {

  static final String COOKIE_NAME = "__Host-SAIRO-OPS-REFRESH";

  public record EnrollRequest(@NotBlank @Size(max = 80) String label) {}

  private final OperatorTrustedDeviceService devices;
  private final OperatorSessionManager sessions;
  private final OperatorStepUpState stepUp;
  private final PrincipalSessions principalSessions;
  private final Clock clock;

  public OperatorTrustedDeviceController(
      OperatorTrustedDeviceService devices,
      OperatorSessionManager sessions,
      OperatorStepUpState stepUp,
      PrincipalSessions principalSessions,
      Clock clock) {
    this.devices = devices;
    this.sessions = sessions;
    this.stepUp = stepUp;
    this.principalSessions = principalSessions;
    this.clock = clock;
  }

  @Operation(summary = "운영자 신뢰 기기 등록")
  @PostMapping("/trusted-devices")
  @RequiresAccess(AccessPermission.OPERATOR)
  @ResponseStatus(HttpStatus.CREATED)
  public List<Item> enroll(
      @AuthenticationPrincipal OperatorPrincipal operator,
      @Valid @RequestBody EnrollRequest body,
      @CookieValue(name = COOKIE_NAME, required = false) String token,
      HttpServletRequest request,
      HttpServletResponse response,
      HttpSession session) {
    if (!devices.enabled()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (!OperatorTrustedDeviceState.hasFreshMfa(session, clock.instant())) {
      stepUp.require(session);
    }
    if (OperatorTrustedDeviceState.deviceId(session) != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Credential credential =
        devices.enroll(
            operator.operatorId(),
            body.label().strip(),
            request.getHeader(HttpHeaders.USER_AGENT),
            token);
    OperatorTrustedDeviceState.bind(session, credential.deviceId());
    setCookie(
        response, credential.token(), Duration.between(clock.instant(), credential.expiresAt()));
    return list(operator, request, response);
  }

  @Operation(summary = "운영자 신뢰 기기 조회")
  @GetMapping("/trusted-devices")
  @RequiresAccess(AccessPermission.OPERATOR)
  public List<Item> list(
      @AuthenticationPrincipal OperatorPrincipal operator,
      HttpServletRequest request,
      HttpServletResponse response) {
    noCache(response);
    return devices.list(
        operator.operatorId(), OperatorTrustedDeviceState.deviceId(request.getSession(false)));
  }

  @Operation(summary = "운영자 신뢰 기기 해제")
  @DeleteMapping("/trusted-devices/{id}")
  @RequiresAccess(AccessPermission.OPERATOR)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void revoke(
      @AuthenticationPrincipal OperatorPrincipal operator,
      @PathVariable UUID id,
      HttpServletRequest request,
      HttpServletResponse response) {
    noCache(response);
    devices.revoke(operator.operatorId(), id);
    if (id.equals(OperatorTrustedDeviceState.deviceId(request.getSession(false)))) {
      sessions.end(request);
      clearCookie(response);
    }
  }

  @Operation(summary = "운영자 신뢰 기기 전체 해제")
  @DeleteMapping("/trusted-devices")
  @RequiresAccess(AccessPermission.OPERATOR)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void revokeAll(
      @AuthenticationPrincipal OperatorPrincipal operator,
      HttpServletRequest request,
      HttpServletResponse response) {
    noCache(response);
    devices.revokeAllLocked(operator.operatorId());
    sessions.end(request);
    principalSessions.terminateAll(PrincipalSessions.operatorPrincipalName(operator.operatorId()));
    clearCookie(response);
  }

  @Operation(summary = "운영자 신뢰 기기 세션 갱신")
  @PostMapping("/refresh")
  @RequiresAccess(AccessPermission.PUBLIC)
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void refresh(
      @CookieValue(name = COOKIE_NAME, required = false) String token,
      HttpServletRequest request,
      HttpServletResponse response) {
    noCache(response);
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null
        && !(authentication instanceof AnonymousAuthenticationToken)
        && !(authentication.getPrincipal() instanceof OperatorPrincipal)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Long currentOwner =
        authentication != null
                && authentication.getPrincipal() instanceof OperatorPrincipal operator
            ? operator.operatorId()
            : null;
    Credential credential =
        devices.rotate(token, request.getHeader(HttpHeaders.USER_AGENT), currentOwner).orElse(null);
    if (credential == null) {
      clearCookie(response);
      throw new BusinessException(ErrorCode.UNAUTHENTICATED);
    }
    HttpSession session = sessions.begin(request, response, credential.principal());
    OperatorTrustedDeviceState.bind(session, credential.deviceId());
    setCookie(
        response, credential.token(), Duration.between(clock.instant(), credential.expiresAt()));
  }

  static void issueCookie(HttpServletResponse response, Credential credential, Clock clock) {
    setCookie(
        response, credential.token(), Duration.between(clock.instant(), credential.expiresAt()));
  }

  static void clearCookie(HttpServletResponse response) {
    setCookie(response, "", Duration.ZERO);
  }

  private static void noCache(HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
  }

  private static void setCookie(HttpServletResponse response, String value, Duration age) {
    noCache(response);
    ResponseCookie cookie =
        ResponseCookie.from(COOKIE_NAME, value)
            .httpOnly(true)
            .secure(true)
            .sameSite("Strict")
            .path("/")
            .maxAge(age.isNegative() ? Duration.ZERO : age)
            .build();
    response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
  }
}
