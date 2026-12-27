package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository.Grant;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Profile("!migrate")
@Service
public class AppSessionService {

  private static final Pattern CODE = Pattern.compile("^[A-Za-z0-9_-]{43}$");
  private static final Pattern VERIFIER = Pattern.compile("^[A-Za-z0-9._~-]{43,128}$");

  public record Exchange(StaffPrincipal principal, boolean signupCompleted, long epoch) {}

  private final AppLoginCodeRepository codeRepository;
  private final AppUserRepository appUserRepository;
  private final MemberPrincipalFactory principalFactory;
  private final RequestRateLimiter rateLimiter;
  private final KakaoAppLoginProperties properties;
  private final SessionEpoch sessionEpoch;

  public AppSessionService(
      AppLoginCodeRepository codeRepository,
      AppUserRepository appUserRepository,
      MemberPrincipalFactory principalFactory,
      RequestRateLimiter rateLimiter,
      KakaoAppLoginProperties properties,
      SessionEpoch sessionEpoch) {
    this.codeRepository = codeRepository;
    this.appUserRepository = appUserRepository;
    this.principalFactory = principalFactory;
    this.rateLimiter = rateLimiter;
    this.properties = properties;
    this.sessionEpoch = sessionEpoch;
  }

  @Transactional
  public Exchange exchange(String code, String codeVerifier, String clientIp) {
    rateLimiter.hit(MobileRateLimits.APP_LOGIN_EXCHANGE_IP, clientIp);
    if (!properties.enabled()) {
      throw fail("DISABLED");
    }
    if (code == null || !CODE.matcher(code).matches()) {
      throw fail("FORMAT");
    }
    Grant grant = codeRepository.consume(code).orElseThrow(() -> fail("UNKNOWN_OR_EXPIRED"));
    if (codeVerifier == null
        || !VERIFIER.matcher(codeVerifier).matches()
        || !HmacSupport.constantTimeEquals(challengeOf(codeVerifier), grant.challenge())) {
      throw fail("PKCE_MISMATCH");
    }
    requireSameEpoch(grant.userId(), grant.epoch());
    AppUser user = lockedLinkedUser(grant.userId());
    return new Exchange(principalFactory.create(user), user.isSignupCompleted(), grant.epoch());
  }

  @Transactional
  public void confirmUnchanged(Exchange exchange) {
    Long userId = exchange.principal().userId();
    requireSameEpoch(userId, exchange.epoch());
    AppUser user = lockedLinkedUser(userId);
    if (!exchange.principal().equals(principalFactory.create(user))) {
      throw fail("PRINCIPAL_CHANGED");
    }
  }

  private void requireSameEpoch(Long userId, long epoch) {
    if (sessionEpoch.current(userId) != epoch) {
      throw fail("SESSION_EPOCH_CHANGED");
    }
  }

  private AppUser lockedLinkedUser(Long userId) {
    AppUser user = appUserRepository.findForShare(userId).filter(AppUser::isActive).orElse(null);
    if (user == null) {
      throw fail("ACCOUNT_INACTIVE");
    }
    if (!user.hasKakaoLogin()) {
      throw fail("KAKAO_UNLINKED");
    }
    return user;
  }

  static String challengeOf(String codeVerifier) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", e);
    }
  }

  private static BusinessException fail(String reason) {
    log.warn("앱 로그인 코드 교환이 거절됐습니다. reason={}", reason);
    return new BusinessException(ErrorCode.APP_LOGIN_CODE_INVALID);
  }
}
