package com.sairo.be.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sairo.be.demo.config.DemoProfileGuard;
import com.sairo.be.demo.controller.DemoLoginController;
import com.sairo.be.demo.service.DemoLoginService;
import com.sairo.be.demo.support.DemoTestTokens;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

class DemoProfileIsolationTest {

  private static final String DEMO_PACKAGE = "com.sairo.be.demo.";

  @Configuration(proxyBeanMethods = false)
  @ComponentScan(
      basePackages = "com.sairo.be.demo",
      excludeFilters =
          @ComponentScan.Filter(
              type = FilterType.ASSIGNABLE_TYPE,
              classes = {MockLoginService.class, ScanDemoPackage.class}))
  static class ScanDemoPackage {}

  @Configuration(proxyBeanMethods = false)
  static class MockLoginService {

    @Bean
    DemoLoginService demoLoginService() {
      return mock(DemoLoginService.class);
    }
  }

  private static boolean isDemoBean(String className) {
    return className != null
        && className.startsWith(DEMO_PACKAGE)
        && !className.startsWith(DemoProfileIsolationTest.class.getName());
  }

  private static ApplicationContextRunner withProfiles(String... profiles) {
    return new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles));
  }

  @Test
  void prod_프로필에서는_시연_빈과_로그인_엔드포인트가_하나도_없다() {
    withProfiles("prod")
        .withUserConfiguration(ScanDemoPackage.class)
        .withPropertyValues(
            "sairo.demo.seed-enabled=true",
            "sairo.demo.login-tokens=owner=" + DemoTestTokens.random())
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(DemoLoginController.class);
              assertThat(context).doesNotHaveBean(DemoLoginService.class);
              assertThat(context).doesNotHaveBean(DemoProfileGuard.class);
              assertThat(
                      Arrays.stream(context.getBeanDefinitionNames())
                          .map(context.getBeanFactory()::getBeanDefinition)
                          .map(BeanDefinition::getBeanClassName)
                          .filter(DemoProfileIsolationTest::isDemoBean))
                  .isEmpty();
            });
  }

  @Test
  void 프로필이_없거나_local이어도_시연_빈은_없다() {
    for (String[] profiles : new String[][] {{}, {"local"}}) {
      withProfiles(profiles)
          .withUserConfiguration(ScanDemoPackage.class)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(
                        Arrays.stream(context.getBeanDefinitionNames())
                            .map(context.getBeanFactory()::getBeanDefinition)
                            .map(BeanDefinition::getBeanClassName)
                            .filter(DemoProfileIsolationTest::isDemoBean))
                    .isEmpty();
              });
    }
  }

  @Test
  void demo를_prod나_migrate와_함께_켜면_기동이_실패한다() {
    for (String other : new String[] {"prod", "migrate"}) {
      withProfiles("demo", other)
          .withUserConfiguration(DemoProfileGuard.class)
          .run(
              context ->
                  assertThat(context)
                      .getFailure()
                      .isInstanceOf(IllegalStateException.class)
                      .hasMessageContaining("demo"));
    }
  }

  @Test
  void demo만_켜면_보호_장치는_통과한다() {
    withProfiles("demo")
        .withUserConfiguration(DemoProfileGuard.class)
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void 로그인_토큰이_없으면_demo_프로필이어도_로그인_엔드포인트를_만들지_않는다() {
    withProfiles("demo")
        .withUserConfiguration(MockLoginService.class, DemoLoginController.class)
        .run(context -> assertThat(context).doesNotHaveBean(DemoLoginController.class));
    withProfiles("demo")
        .withUserConfiguration(MockLoginService.class, DemoLoginController.class)
        .withPropertyValues("sairo.demo.login-tokens= ")
        .run(context -> assertThat(context).doesNotHaveBean(DemoLoginController.class));
  }

  @Test
  void 로그인_토큰이_있을_때만_demo_프로필에_로그인_엔드포인트가_생긴다() {
    withProfiles("demo")
        .withUserConfiguration(MockLoginService.class, DemoLoginController.class)
        .withPropertyValues("sairo.demo.login-tokens=owner=" + DemoTestTokens.random())
        .run(context -> assertThat(context).hasSingleBean(DemoLoginController.class));
  }
}
