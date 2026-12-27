package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TokenGenerator;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class KakaoAppLoginService {

  public static final String CLIENT_APP = "app";
  public static final Duration CODE_TIME_TO_LIVE = Duration.ofSeconds(60);
  private static final Pattern CHALLENGE = Pattern.compile("^[A-Za-z0-9_-]{43}$");

  public record AppLoginContext(String redirectUri, String codeChallenge) {}

  public record LoginSnapshot(Long userId, long epoch) {}

  private final KakaoAppLoginProperties properties;
  private final AppLoginCodeRepository codeRepository;
  private final TokenGenerator tokenGenerator;
  private final OAuthStateService stateService;
  private final RequestRateLimiter rateLimiter;
  private final SessionEpoch sessionEpoch;

  public KakaoAppLoginService(
      KakaoAppLoginProperties properties,
      AppLoginCodeRepository codeRepository,
      TokenGenerator tokenGenerator,
      OAuthStateService stateService,
      RequestRateLimiter rateLimiter,
      SessionEpoch sessionEpoch) {
    this.properties = properties;
    this.codeRepository = codeRepository;
    this.tokenGenerator = tokenGenerator;
    this.stateService = stateService;
    this.rateLimiter = rateLimiter;
    this.sessionEpoch = sessionEpoch;
  }

  public Optional<AppLoginContext> parseStart(
      String client,
      String codeChallenge,
      String appRedirect,
      KakaoAuthFlow flow,
      String clientIp) {
    if (client == null) {
      if (codeChallenge != null || appRedirect != null) {
        throw invalid("client", FieldErrorCode.REQUIRED, "앱 로그인 값은 client=app과 함께 보내야 합니다.");
      }
      return Optional.empty();
    }
    if (!CLIENT_APP.equals(client)) {
      throw invalid("client", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 client 값입니다.");
    }
    if (flow != KakaoAuthFlow.LOGIN) {
      throw invalid("purpose", FieldErrorCode.NOT_APPLICABLE, "앱 로그인은 로그인·가입 용도에만 쓸 수 있습니다.");
    }
    if (!properties.enabled()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    rateLimiter.hit(MobileRateLimits.APP_LOGIN_START_IP, clientIp);
    if (codeChallenge == null || !CHALLENGE.matcher(codeChallenge).matches()) {
      throw invalid("codeChallenge", FieldErrorCode.INVALID_FORMAT, "codeChallenge 형식이 올바르지 않습니다.");
    }
    if (!properties.allows(appRedirect)) {
      throw invalid("appRedirect", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 appRedirect 값입니다.");
    }
    return Optional.of(new AppLoginContext(appRedirect, codeChallenge));
  }

  public OAuthStateService.AppBinding bindingOf(AppLoginContext context) {
    return new OAuthStateService.AppBinding(context.redirectUri(), context.codeChallenge());
  }

  public boolean isAppState(String state) {
    return stateService.isAppState(state);
  }

  public Optional<AppLoginContext> consumeState(
      HttpSession session, String state, String clientIp) {
    rateLimiter.hit(MobileRateLimits.APP_LOGIN_CALLBACK_IP, clientIp);
    if (session == null) {
      return Optional.empty();
    }
    return stateService
        .consumeApp(session.getId(), state)
        .filter(
            binding ->
                properties.allows(binding.redirectUri())
                    && CHALLENGE.matcher(binding.codeChallenge()).matches())
        .map(binding -> new AppLoginContext(binding.redirectUri(), binding.codeChallenge()));
  }

  public LoginSnapshot snapshotBeforeLogin(Optional<Long> knownUserId) {
    return knownUserId
        .map(userId -> new LoginSnapshot(userId, sessionEpoch.current(userId)))
        .orElseGet(() -> new LoginSnapshot(null, 0L));
  }

  public String issueCode(Long userId, LoginSnapshot snapshot, AppLoginContext context) {
    long epoch = userId.equals(snapshot.userId()) ? snapshot.epoch() : 0L;
    String code = tokenGenerator.randomToken();
    codeRepository.save(code, userId, epoch, context.codeChallenge(), CODE_TIME_TO_LIVE);
    return code;
  }

  public String successLocation(AppLoginContext context, String code) {
    return context.redirectUri() + "?code=" + code;
  }

  public String failureLocation(AppLoginContext context, String error) {
    return context.redirectUri() + "?error=" + error;
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
