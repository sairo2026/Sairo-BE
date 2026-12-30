package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class GoogleSheetsPolicyTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(GoogleSheetsPolicy.class, GoogleDriveClient.class)
          .withPropertyValues(
              "spring.profiles.active=prod",
              "sairo.google-sheets.enabled=true",
              "sairo.google-sheets.client-id=client",
              "sairo.google-sheets.picker-api-key=picker",
              "sairo.google-sheets.app-id=1234");

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://127.0.0.1:8080",
        "http://www.googleapis.com",
        "https://www.googleapis.com.example.com",
        "https://www.googleapis.com@example.com",
        "http://169.254.169.254",
        "not a url"
      })
  void 구글이_아닌_주소가_남아_있으면_서버는_뜨고_이_기능만_꺼진다(String url, CapturedOutput output) {
    for (String name : new String[] {"api-base-url", "oauth-base-url"}) {
      runner
          .withPropertyValues("sairo.google-sheets." + name + "=" + url)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(GoogleSheetsPolicy.class).describe()).isNull();
              });
    }
    assertThat(output.getAll()).contains("이 기능을 끕니다").doesNotContain(url);
  }

  @Test
  void 주소를_비우거나_구글_주소를_적으면_켜진다() {
    runner.run(
        context -> assertThat(context.getBean(GoogleSheetsPolicy.class).describe()).isNotNull());
    runner
        .withPropertyValues(
            "sairo.google-sheets.api-base-url=https://www.googleapis.com",
            "sairo.google-sheets.oauth-base-url=https://oauth2.googleapis.com")
        .run(
            context ->
                assertThat(context.getBean(GoogleSheetsPolicy.class).describe()).isNotNull());
  }
}
