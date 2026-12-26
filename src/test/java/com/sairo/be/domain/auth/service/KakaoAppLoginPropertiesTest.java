package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class KakaoAppLoginPropertiesTest {

  private static KakaoAppLoginProperties bind(Map<String, String> values) {
    return new Binder(new MapConfigurationPropertySource(values))
        .bindOrCreate("sairo.kakao", KakaoAppLoginProperties.class);
  }

  @Test
  void 기본값은_비어_있어_기능이_꺼져_있다() {
    KakaoAppLoginProperties properties = bind(Map.of());

    assertThat(properties.enabled()).isFalse();
    assertThat(properties.allows("sairo://auth/kakao")).isFalse();
    assertThat(KakaoAppLoginProperties.disabled().enabled()).isFalse();
  }

  @Test
  void 쉼표_목록을_읽고_정확히_같은_문자열만_허용한다() {
    KakaoAppLoginProperties properties =
        bind(
            Map.of(
                "sairo.kakao.app-return-uris", "sairo://auth/kakao, https://app.example.com/auth"));

    assertThat(properties.enabled()).isTrue();
    assertThat(properties.appReturnUris())
        .containsExactly("sairo://auth/kakao", "https://app.example.com/auth");
    assertThat(properties.allows("sairo://auth/kakao")).isTrue();
    assertThat(properties.allows("https://app.example.com/auth")).isTrue();
    assertThat(properties.allows("sairo://auth/kakao/")).isFalse();
    assertThat(properties.allows("SAIRO://auth/kakao")).isFalse();
    assertThat(properties.allows("https://app.example.com/auth?x=1")).isFalse();
    assertThat(properties.allows("https://app.example.com")).isFalse();
    assertThat(properties.allows(null)).isFalse();
    assertThat(properties.allows("")).isFalse();
  }

  @Test
  void 빈_값과_중복은_걸러낸다() {
    KakaoAppLoginProperties properties =
        new KakaoAppLoginProperties(List.of(" ", "sairo://a/b", "sairo://a/b"));

    assertThat(properties.appReturnUris()).containsExactly("sairo://a/b");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://app.example.com/auth",
        "javascript:alert(1)",
        "data:text/html,x",
        "file:///etc/passwd",
        "ftp://x.example.com/a",
        "intent://x#Intent;end",
        "sairo:opaque",
        "sairo://a/b?x=1",
        "sairo://a/b#frag",
        "https://user@app.example.com/a",
        "https:///nohost",
        "/relative/path",
        "sairo://a/b c",
        "Sairo://a/b",
        "1sairo://a/b"
      })
  void 위험하거나_형식이_틀린_주소는_설정_단계에서_거부한다(String uri) {
    assertThatThrownBy(() -> new KakaoAppLoginProperties(List.of(uri)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void 너무_긴_주소는_거부한다() {
    assertThatThrownBy(() -> new KakaoAppLoginProperties(List.of("sairo://a/" + "b".repeat(300))))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
