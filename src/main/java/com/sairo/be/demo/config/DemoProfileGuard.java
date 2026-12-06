package com.sairo.be.demo.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Profile("demo")
@Component
public class DemoProfileGuard implements BeanFactoryPostProcessor, EnvironmentAware {

  static final Profiles FORBIDDEN = Profiles.of("prod | migrate");

  private Environment environment;

  @Override
  public void setEnvironment(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (environment != null && environment.acceptsProfiles(FORBIDDEN)) {
      throw new IllegalStateException("demo 프로필은 prod·migrate 프로필과 함께 켤 수 없습니다.");
    }
  }
}
