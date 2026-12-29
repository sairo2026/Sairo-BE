package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

class AuthResponseDefaultsTest {

  private final ApplicationContextRunner shipped =
      new ApplicationContextRunner()
          .withInitializer(
              context ->
                  context
                      .getBeanFactory()
                      .setConversionService(ApplicationConversionService.getSharedInstance()))
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withBean(LoginFailureFloor.class)
          .withBean(AuthBackgroundTasks.class);

  @ParameterizedTest
  @ValueSource(strings = {"local", "prod"})
  void 따로_정하지_않으면_로그인_실패는_500밀리초를_채우고_발송은_뒤에서_한다(String profile) {
    shipped
        .withPropertyValues("spring.profiles.active=" + profile)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(
                      ReflectionTestUtils.getField(
                          context.getBean(LoginFailureFloor.class), "floorNanos"))
                  .isEqualTo(Duration.ofMillis(500).toNanos());
              assertThat(
                      ReflectionTestUtils.getField(
                          context.getBean(AuthBackgroundTasks.class), "async"))
                  .isEqualTo(true);
            });
  }
}
