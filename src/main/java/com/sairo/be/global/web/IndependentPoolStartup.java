package com.sairo.be.global.web;

import com.sairo.be.global.support.IndependentTransactions;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 2)
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
public class IndependentPoolStartup implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(IndependentPoolStartup.class);
  private static final long RETRY_MILLIS = 250;

  private final IndependentTransactions independent;
  private final String runtimeMode;
  private final Duration limit;
  private final CountDownLatch connected = new CountDownLatch(1);

  public IndependentPoolStartup(
      IndependentTransactions independent,
      @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode,
      @Value("${sairo.warmup.independent-pool-limit:PT15S}") Duration limit) {
    this.independent = independent;
    this.runtimeMode = runtimeMode;
    this.limit = limit;
  }

  @Override
  public void run(ApplicationArguments args) {
    if ("OPERATOR".equalsIgnoreCase(runtimeMode.strip())) {
      return;
    }
    Thread.ofPlatform().daemon().name("independent-pool-startup").start(this::connect);
    try {
      if (!connected.await(limit.toNanos(), TimeUnit.NANOSECONDS)) {
        log.error("전용 연결 풀이 {}초 안에 접속하지 못했습니다. 접속은 뒤에서 계속 시도하고 기동을 이어 갑니다.", limit.toSeconds());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("전용 연결 풀 준비를 기다리다 중단됐습니다.");
    }
  }

  boolean ready() {
    return connected.getCount() == 0;
  }

  private void connect() {
    long started = System.nanoTime();
    try {
      while (!independent.connect()) {
        if (independent.closed()) {
          return;
        }
        Thread.sleep(RETRY_MILLIS);
      }
      connected.countDown();
      log.info("전용 연결 풀 접속 완료: {}ms", Duration.ofNanos(System.nanoTime() - started).toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
