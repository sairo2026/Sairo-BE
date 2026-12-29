package com.sairo.be.domain.auth.service;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class LoginFailureFloor {

  private final long floorNanos;

  public LoginFailureFloor(@Value("${sairo.auth.login-failure-floor:500ms}") Duration floor) {
    this.floorNanos = floor.toNanos();
  }

  public void await(long startedNanos) {
    long remaining = floorNanos - (System.nanoTime() - startedNanos);
    if (remaining <= 0) {
      return;
    }
    try {
      TimeUnit.NANOSECONDS.sleep(remaining);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
