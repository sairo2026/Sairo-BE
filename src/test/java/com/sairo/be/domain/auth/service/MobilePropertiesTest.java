package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.auth.entity.MobilePlatform;
import com.sairo.be.domain.auth.service.MobileProperties.PlatformPolicy;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class MobilePropertiesTest {

  private static MobileProperties bind(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate("sairo.mobile", MobileProperties.class);
  }

  @Test
  void 설정이_없으면_정책이_없는_기본값이다() {
    MobileProperties properties = bind(Map.of());

    assertThat(properties.maxDevicesPerUser()).isEqualTo(10);
    assertThat(properties.deviceRegistrationEnabled()).isFalse();
    assertThat(properties.policyOf(MobilePlatform.IOS).minSupportedBuild()).isZero();
    assertThat(properties.policyOf(MobilePlatform.ANDROID).recommendedBuild()).isZero();
    assertThat(properties.policyOf(MobilePlatform.IOS).storeUrl()).isNull();
  }

  @Test
  void 플랫폼별_값을_읽는다() {
    MobileProperties properties =
        bind(
            Map.of(
                "sairo.mobile.ios.min-supported-build", "20",
                "sairo.mobile.ios.recommended-build", "30",
                "sairo.mobile.ios.message", "업데이트해 주세요",
                "sairo.mobile.ios.store-url", "https://store.example.com/app",
                "sairo.mobile.android.min-supported-build", "5",
                "sairo.mobile.max-devices-per-user", "3",
                "sairo.mobile.device-registration-enabled", "true"));

    PlatformPolicy ios = properties.policyOf(MobilePlatform.IOS);
    assertThat(ios.minSupportedBuild()).isEqualTo(20);
    assertThat(ios.recommendedBuild()).isEqualTo(30);
    assertThat(ios.message()).isEqualTo("업데이트해 주세요");
    assertThat(ios.storeUrl()).isEqualTo("https://store.example.com/app");
    assertThat(properties.policyOf(MobilePlatform.ANDROID).minSupportedBuild()).isEqualTo(5);
    assertThat(properties.maxDevicesPerUser()).isEqualTo(3);
    assertThat(properties.deviceRegistrationEnabled()).isTrue();
  }

  @Test
  void 권장_빌드가_최소_지원_빌드보다_작으면_최소_지원_빌드로_맞춘다() {
    PlatformPolicy policy = new PlatformPolicy(20, 10, null, null);

    assertThat(policy.recommendedBuild()).isEqualTo(20);
  }

  @Test
  void 스토어_주소는_https만_받는다() {
    assertThatThrownBy(() -> new PlatformPolicy(0, 0, null, "http://store.example.com/app"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PlatformPolicy(0, 0, null, "javascript:alert(1)"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PlatformPolicy(0, 0, null, "https://user@store.example.com/app"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PlatformPolicy(0, 0, null, "https://store.example.com/a b"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(new PlatformPolicy(0, 0, null, "  ").storeUrl()).isNull();
  }

  @Test
  void 범위를_벗어난_값은_시작_때_거절한다() {
    assertThatThrownBy(() -> new PlatformPolicy(-1, 0, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PlatformPolicy(0, 1_000_000_000, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PlatformPolicy(0, 0, "가".repeat(201), null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new PlatformPolicy(0, 0, "줄\n바꿈", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new MobileProperties(null, null, 0, false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new MobileProperties(null, null, 51, false))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void 플랫폼_문자열은_대문자_정확_일치만_받는다() {
    assertThat(MobilePlatform.parse("IOS")).contains(MobilePlatform.IOS);
    assertThat(MobilePlatform.parse("ANDROID")).contains(MobilePlatform.ANDROID);
    assertThat(MobilePlatform.parse("ios")).isEmpty();
    assertThat(MobilePlatform.parse(" IOS")).isEmpty();
    assertThat(MobilePlatform.parse(null)).isEmpty();
    assertThat(MobilePlatform.parse("")).isEmpty();
  }
}
