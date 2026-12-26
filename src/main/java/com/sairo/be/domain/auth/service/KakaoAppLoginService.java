package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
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
  public static final String REDIRECT_ATTRIBUTE = "KAKAO_APP_REDIRECT";
  public static final String CHALLENGE_ATTRIBUTE = "KAKAO_APP_CHALLENGE";

  private static final Pattern CHALLENGE = Pattern.compile("^[A-Za-z0-9_-]{43}$");

  public record AppLoginContext(String redirectUri, String codeChallenge) {}

  private final KakaoAppLoginProperties properties;
  private final AppLoginCodeRepository codeRepository;
  private final TokenGenerator tokenGenerator;

  public KakaoAppLoginService(
      KakaoAppLoginProperties properties,
      AppLoginCodeRepository codeRepository,
      TokenGenerator tokenGenerator) {
    this.properties = properties;
    this.codeRepository = codeRepository;
    this.tokenGenerator = tokenGenerator;
  }

  public Optional<AppLoginContext> parseStart(
      String client, String codeChallenge, String appRedirect, KakaoAuthFlow flow) {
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
    if (codeChallenge == null || !CHALLENGE.matcher(codeChallenge).matches()) {
      throw invalid("codeChallenge", FieldErrorCode.INVALID_FORMAT, "codeChallenge 형식이 올바르지 않습니다.");
    }
    if (!properties.allows(appRedirect)) {
      throw invalid("appRedirect", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 appRedirect 값입니다.");
    }
    return Optional.of(new AppLoginContext(appRedirect, codeChallenge));
  }

  public void bind(HttpSession session, Optional<AppLoginContext> context) {
    session.removeAttribute(REDIRECT_ATTRIBUTE);
    session.removeAttribute(CHALLENGE_ATTRIBUTE);
    context.ifPresent(
        value -> {
          session.setAttribute(REDIRECT_ATTRIBUTE, value.redirectUri());
          session.setAttribute(CHALLENGE_ATTRIBUTE, value.codeChallenge());
        });
  }

  public Optional<AppLoginContext> take(HttpSession session) {
    if (session == null) {
      return Optional.empty();
    }
    Object redirect = session.getAttribute(REDIRECT_ATTRIBUTE);
    Object challenge = session.getAttribute(CHALLENGE_ATTRIBUTE);
    session.removeAttribute(REDIRECT_ATTRIBUTE);
    session.removeAttribute(CHALLENGE_ATTRIBUTE);
    if (redirect instanceof String uri
        && challenge instanceof String value
        && properties.allows(uri)
        && CHALLENGE.matcher(value).matches()) {
      return Optional.of(new AppLoginContext(uri, value));
    }
    return Optional.empty();
  }

  public String issueCode(Long userId, AppLoginContext context) {
    String code = tokenGenerator.randomToken();
    codeRepository.save(code, userId, context.codeChallenge(), CODE_TIME_TO_LIVE);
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
