package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 비용이 큰 정확한 건수 계산을 사무소·조건별로 하나만 실행하고 동시에 실행되는 수를 제한한다. */
@Component
public class ExactCountGate {

  public record Key(String scope, long officeId, Object criteria) {}

  private static final long RETRY_AFTER_SECONDS = 5;

  private final Semaphore permits;
  private final long waitMillis;
  private final ConcurrentHashMap<Key, CompletableFuture<Long>> inflight =
      new ConcurrentHashMap<>();

  public ExactCountGate(
      @Value("${sairo.count.exact-concurrency:2}") int concurrency,
      @Value("${sairo.count.exact-wait-ms:30000}") long waitMillis) {
    if (concurrency < 1 || waitMillis < 1) {
      throw new IllegalArgumentException("정확한 건수 계산의 동시 실행 수와 대기 시간은 1 이상이어야 한다");
    }
    this.permits = new Semaphore(concurrency, true);
    this.waitMillis = waitMillis;
  }

  public long count(Key key, LongSupplier compute) {
    CompletableFuture<Long> mine = new CompletableFuture<>();
    CompletableFuture<Long> running = inflight.putIfAbsent(key, mine);
    if (running != null) {
      return join(running);
    }
    try {
      if (!permits.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
        BusinessException busy = BusinessException.rateLimited(RETRY_AFTER_SECONDS);
        mine.completeExceptionally(busy);
        throw busy;
      }
      try {
        long value = compute.getAsLong();
        mine.complete(value);
        return value;
      } finally {
        permits.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      BusinessException busy = BusinessException.rateLimited(RETRY_AFTER_SECONDS);
      mine.completeExceptionally(busy);
      throw busy;
    } catch (RuntimeException | Error e) {
      mine.completeExceptionally(e);
      throw e;
    } finally {
      inflight.remove(key, mine);
    }
  }

  int availablePermits() {
    return permits.availablePermits();
  }

  int inflightCount() {
    return inflight.size();
  }

  private long join(CompletableFuture<Long> running) {
    try {
      return running.get(waitMillis * 2, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    } catch (TimeoutException e) {
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
  }
}
