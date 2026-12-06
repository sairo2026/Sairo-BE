package com.sairo.be.global.config;

import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 운영 프로필은 로컬 개발용 기본값이거나 빈 값인 비밀 설정이 하나라도 있으면 기동을 거부한다. 메시지에는 설정 이름만 담고 값은 담지 않는다. */
@Profile("prod & !migrate")
@Component
public class ProductionSecretGuard implements BeanFactoryPostProcessor, EnvironmentAware {

  static final List<String> SENSITIVE_PROPERTIES =
      List.of(
          "sairo.security.ticket-secret",
          "sairo.security.rate-limit-hmac-secret",
          "sairo.security.kakao-key-hmac-secret",
          "sairo.security.unsubscribe-secret",
          "sairo.security.kakao-key-encryption-secret",
          "sairo.public-link.hmac-secret",
          "sairo.billing.key-encryption-secret");

  private static final String LOCAL_DEFAULT_MARKER = "do-not-use-in-prod";

  private Environment environment;

  @Override
  public void setEnvironment(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (environment == null) {
      return;
    }
    List<String> rejected =
        SENSITIVE_PROPERTIES.stream()
            .filter(name -> !isAcceptable(environment.getProperty(name)))
            .toList();
    if (!rejected.isEmpty()) {
      throw new IllegalStateException(
          "운영 프로필의 비밀 설정이 비어 있거나 로컬 기본값입니다: " + String.join(", ", rejected));
    }
  }

  private static boolean isAcceptable(String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    String normalized = value.strip().toLowerCase(Locale.ROOT);
    return !normalized.contains(LOCAL_DEFAULT_MARKER) && !normalized.equals("null");
  }
}
