package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.BusinessException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.DeferredResult;

@Profile("!migrate")
@Component
public class LoginFailureFloor {

  private static final long REPLY_MARGIN_MILLIS = 10_000;

  private final long floorNanos;

  public LoginFailureFloor(@Value("${sairo.auth.login-failure-floor:500ms}") Duration floor) {
    this.floorNanos = floor.toNanos();
  }

  public DeferredResult<Object> answerAfterFloor(long startedNanos, BusinessException failure) {
    long remaining = floorNanos - (System.nanoTime() - startedNanos);
    if (remaining <= 0) {
      throw failure;
    }
    DeferredResult<Object> answer =
        new DeferredResult<>(
            TimeUnit.NANOSECONDS.toMillis(remaining) + REPLY_MARGIN_MILLIS, failure);
    CompletableFuture.delayedExecutor(remaining, TimeUnit.NANOSECONDS)
        .execute(() -> answer.setErrorResult(failure));
    return answer;
  }
}
