package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.auth.dto.response.AppVersionPolicyResponse;
import com.sairo.be.domain.auth.service.MobileProperties.PlatformPolicy;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.RequestRateLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AppVersionPolicyServiceTest {

  private static final PlatformPolicy POLICY =
      new PlatformPolicy(20, 30, "새 버전이 나왔습니다.", "https://store.example.com/app");

  @Test
  void 최소_지원_빌드_미만은_업데이트_필수다() {
    AppVersionPolicyResponse response = AppVersionPolicyService.evaluate(POLICY, 19);

    assertThat(response.status()).isEqualTo("UPDATE_REQUIRED");
    assertThat(response.message()).isEqualTo("새 버전이 나왔습니다.");
    assertThat(response.storeUrl()).isEqualTo("https://store.example.com/app");
    assertThat(response.minSupportedBuild()).isEqualTo(20);
    assertThat(response.recommendedBuild()).isEqualTo(30);
  }

  @Test
  void 최소_지원_빌드_이상_권장_빌드_미만은_업데이트_권장이다() {
    assertThat(AppVersionPolicyService.evaluate(POLICY, 20).status())
        .isEqualTo("UPDATE_RECOMMENDED");
    assertThat(AppVersionPolicyService.evaluate(POLICY, 29).status())
        .isEqualTo("UPDATE_RECOMMENDED");
  }

  @Test
  void 권장_빌드_이상은_지원이고_안내_문구를_싣지_않는다() {
    AppVersionPolicyResponse response = AppVersionPolicyService.evaluate(POLICY, 30);

    assertThat(response.status()).isEqualTo("SUPPORTED");
    assertThat(response.message()).isNull();
    assertThat(AppVersionPolicyService.evaluate(POLICY, 999_999_999).status())
        .isEqualTo("SUPPORTED");
  }

  @Test
  void 정책이_없으면_모든_빌드가_지원이다() {
    PlatformPolicy none = MobileProperties.defaults().ios();

    assertThat(AppVersionPolicyService.evaluate(none, 0).status()).isEqualTo("SUPPORTED");
    assertThat(AppVersionPolicyService.evaluate(none, 1).status()).isEqualTo("SUPPORTED");
    assertThat(AppVersionPolicyService.evaluate(none, 0).storeUrl()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "7", "123456789"})
  void 빌드는_9자리_이하_정수만_받는다(String build) {
    assertThat(AppVersionPolicyService.parseBuild(build)).isEqualTo(Integer.parseInt(build));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", " ", "-1", "1.5", "abc", "1234567890", "١٢٣", "1 ", " 1", "0x10", "1e3"})
  void 빌드가_정수가_아니면_거절한다(String build) {
    assertThat(AppVersionPolicyService.parseBuild(build)).isNull();
  }

  @Test
  void 조회는_먼저_요청_한도를_세고_잘못된_입력을_필드_오류로_거절한다() {
    RequestRateLimiter limiter = mock(RequestRateLimiter.class);
    AppVersionPolicyService service =
        new AppVersionPolicyService(MobileProperties.defaults(), limiter);

    assertThatThrownBy(() -> service.lookup("ios", "5", "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
              assertThat(e.getFieldErrors())
                  .extracting(FieldErrorItem::field)
                  .containsExactly("platform");
            });
    assertThatThrownBy(() -> service.lookup(null, null, "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e ->
                assertThat(e.getFieldErrors())
                    .extracting(FieldErrorItem::field)
                    .containsExactly("platform", "build"));
    verify(limiter, times(2)).hit(MobileRateLimits.VERSION_POLICY_IP, "203.0.113.9");
  }

  @Test
  void 플랫폼마다_따로_정책을_적용한다() {
    MobileProperties properties =
        new MobileProperties(POLICY, new PlatformPolicy(0, 0, null, null), 10, false);
    AppVersionPolicyService service =
        new AppVersionPolicyService(properties, mock(RequestRateLimiter.class));

    assertThat(service.lookup("IOS", "10", "203.0.113.9").status()).isEqualTo("UPDATE_REQUIRED");
    assertThat(service.lookup("ANDROID", "10", "203.0.113.9").status()).isEqualTo("SUPPORTED");
  }
}
