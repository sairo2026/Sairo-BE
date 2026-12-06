package com.sairo.be.demo.service;

import com.sairo.be.demo.config.DemoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("demo")
@Component
public class DemoSeedRunner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(DemoSeedRunner.class);

  private final DemoSeedService seedService;
  private final DemoProperties properties;

  public DemoSeedRunner(DemoSeedService seedService, DemoProperties properties) {
    this.seedService = seedService;
    this.properties = properties;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (!properties.seedEnabled()) {
      seedService.restorePhotos();
      return;
    }
    DemoSeedService.Outcome outcome = seedService.run(properties.reset());
    log.info("시연 데이터 준비 결과: {}", outcome);
  }
}
