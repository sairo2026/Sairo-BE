package com.sairo.be.demo.controller;

import com.sairo.be.demo.service.DemoLoginService;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Profile("demo")
@ConditionalOnExpression("!'${sairo.demo.login-tokens:}'.isBlank()")
@RestController
@RequiresAccess(AccessPermission.PUBLIC)
@Tag(name = "DEMO", description = "시연 환경 전용 로그인")
public class DemoLoginController {

  private final DemoLoginService loginService;

  public DemoLoginController(DemoLoginService loginService) {
    this.loginService = loginService;
  }

  @Operation(
      summary = "시연 구성원 로그인",
      description = "시연 persona 토큰을 확인하고 구성원 세션을 만든 뒤 홈으로 이동(302)한다.")
  @SecurityRequirements
  @GetMapping(DemoLoginService.MEMBER_LOGIN_PATH)
  public void loginMember(
      @RequestParam(required = false) String persona,
      @RequestParam(required = false) String token,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    response.sendRedirect(loginService.loginMember(persona, token, request, response));
  }

  @Operation(summary = "시연 운영자 로그인", description = "시연 운영자 persona 토큰을 확인하고 MFA를 마친 운영자 세션을 만든다.")
  @SecurityRequirements
  @GetMapping(DemoLoginService.OPERATOR_LOGIN_PATH)
  public void loginOperator(
      @RequestParam(required = false) String persona,
      @RequestParam(required = false) String token,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    response.sendRedirect(loginService.loginOperator(persona, token, request, response));
  }
}
