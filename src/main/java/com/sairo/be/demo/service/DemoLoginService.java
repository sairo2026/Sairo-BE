package com.sairo.be.demo.service;

import com.sairo.be.demo.config.DemoProperties;
import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.entity.AuthMethod;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.service.LoginHistoryService;
import com.sairo.be.domain.auth.service.MemberPrincipalFactory;
import com.sairo.be.domain.ops.entity.OperatorStatus;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.MemberSessionManager;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorSessionManager;
import com.sairo.be.global.security.OperatorTrustedDeviceState;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.web.ClientRequestInfo;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("demo")
@Service
public class DemoLoginService {

  public static final String MEMBER_LOGIN_PATH = "/api/demo/login";
  public static final String OPERATOR_LOGIN_PATH = "/api/ops/auth/demo/login";
  static final RateLimitRule RATE_LIMIT =
      RateLimitRule.of("DEMO_LOGIN", 30, Duration.ofMinutes(10));

  private final DemoLoginTokens tokens;
  private final RequestRateLimiter rateLimiter;
  private final AppUserRepository appUserRepository;
  private final MemberPrincipalFactory principalFactory;
  private final LoginHistoryService loginHistoryService;
  private final MemberSessionManager memberSessionManager;
  private final OperatorAccountRepository operatorAccountRepository;
  private final OperatorSessionManager operatorSessionManager;
  private final Clock clock;
  private final String frontendBaseUrl;

  public DemoLoginService(
      DemoProperties properties,
      RequestRateLimiter rateLimiter,
      AppUserRepository appUserRepository,
      MemberPrincipalFactory principalFactory,
      LoginHistoryService loginHistoryService,
      MemberSessionManager memberSessionManager,
      OperatorAccountRepository operatorAccountRepository,
      OperatorSessionManager operatorSessionManager,
      Clock clock,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl) {
    this.tokens = DemoLoginTokens.parse(properties.loginTokens());
    this.rateLimiter = rateLimiter;
    this.appUserRepository = appUserRepository;
    this.principalFactory = principalFactory;
    this.loginHistoryService = loginHistoryService;
    this.memberSessionManager = memberSessionManager;
    this.operatorAccountRepository = operatorAccountRepository;
    this.operatorSessionManager = operatorSessionManager;
    this.clock = clock;
    this.frontendBaseUrl = frontendBaseUrl;
  }

  public String loginMember(
      String personaId, String token, HttpServletRequest request, HttpServletResponse response) {
    ClientRequestInfo client = guard(request);
    if (DemoPersona.find(personaId).filter(DemoPersona::isOperator).isPresent()) {
      return OPERATOR_LOGIN_PATH
          + "?persona="
          + URLEncoder.encode(personaId, StandardCharsets.UTF_8)
          + "&token="
          + URLEncoder.encode(token == null ? "" : token, StandardCharsets.UTF_8);
    }
    DemoPersona persona = verify(personaId, token, DemoPersona.Kind.MEMBER);
    AppUser user =
        appUserRepository
            .findByKakaoProviderKeyAndAccountStatus(persona.providerKey(), AccountStatus.ACTIVE)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    StaffPrincipal principal = principalFactory.create(user);
    if (principal.officeId() == null) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    loginHistoryService.record(user.getId(), AuthMethod.KAKAO, client);
    memberSessionManager.begin(request, response, principal);
    return frontendBaseUrl + "/";
  }

  public String loginOperator(
      String personaId, String token, HttpServletRequest request, HttpServletResponse response) {
    guard(request);
    DemoPersona persona = verify(personaId, token, DemoPersona.Kind.OPERATOR);
    OperatorAccountRepository.Row account =
        operatorAccountRepository
            .findByKakaoProviderKey(persona.providerKey())
            .filter(found -> found.status() == OperatorStatus.ACTIVE)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    OperatorPrincipal principal =
        new OperatorPrincipal(
            account.id(), account.name(), operatorAccountRepository.roles(account.id()));
    HttpSession session = operatorSessionManager.begin(request, response, principal);
    OperatorTrustedDeviceState.verifiedMfa(session, clock.instant());
    return frontendBaseUrl + "/ops";
  }

  private ClientRequestInfo guard(HttpServletRequest request) {
    if (!tokens.isConfigured()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    ClientRequestInfo client = ClientRequestInfo.from(request);
    rateLimiter.hit(RATE_LIMIT, client.ipAddress() == null ? "unknown" : client.ipAddress());
    return client;
  }

  private DemoPersona verify(String personaId, String token, DemoPersona.Kind kind) {
    return tokens
        .verify(personaId, token)
        .filter(persona -> persona.kind() == kind)
        .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN));
  }
}
