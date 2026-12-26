package com.sairo.be.domain.auth.controller;

import com.sairo.be.domain.auth.dto.request.AppSessionRequest;
import com.sairo.be.domain.auth.dto.response.AppSessionResponse;
import com.sairo.be.domain.auth.mapper.AuthMapper;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AppSessionService;
import com.sairo.be.domain.auth.service.AppSessionService.Exchange;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.MemberSessionManager;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.web.ClientRequestInfo;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequestMapping("/api/auth/app-session")
@RequiresAccess(AccessPermission.PUBLIC)
@Tag(name = "MOBILE", description = "모바일 앱 기기 등록·버전 정책·앱 로그인")
public class AppSessionController {

  private final AppSessionService appSessionService;
  private final AccessContextService accessContextService;
  private final MemberSessionManager sessionManager;

  public AppSessionController(
      AppSessionService appSessionService,
      AccessContextService accessContextService,
      MemberSessionManager sessionManager) {
    this.appSessionService = appSessionService;
    this.accessContextService = accessContextService;
    this.sessionManager = sessionManager;
  }

  @Operation(
      summary = "카카오 앱 로그인 코드 교환",
      description =
          "카카오 앱 로그인 복귀 주소로 받은 일회용 코드와 PKCE code_verifier를 보내 세션 쿠키를 받는다. "
              + "코드는 한 번만 쓸 수 있고 60초 안에 만료되며, 실패는 사유와 관계없이 401 APP_LOGIN_CODE_INVALID다.")
  @SecurityRequirements
  @PostMapping
  public AppSessionResponse exchange(
      @Valid @RequestBody AppSessionRequest request,
      HttpServletRequest httpRequest,
      HttpServletResponse httpResponse) {
    Exchange exchange =
        appSessionService.exchange(
            request.code(),
            request.codeVerifier(),
            ClientRequestInfo.from(httpRequest).ipAddress());
    sessionManager.begin(httpRequest, httpResponse, exchange.principal());
    try {
      appSessionService.confirmStillLinked(exchange.principal().userId());
    } catch (BusinessException e) {
      sessionManager.end(httpRequest);
      throw e;
    }
    return new AppSessionResponse(
        exchange.signupCompleted(),
        AuthMapper.toAccessCondition(accessContextService.judge(exchange.principal().userId())));
  }
}
