package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.BusinessException;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class AuthBackgroundTasks implements SmartLifecycle {

  public static final int CAPACITY = 202;
  static final int THREADS = 5;
  static final long RETRY_AFTER_SECONDS = 30;
  private static final int ROOM_AFTER_EXHAUSTION = 20;
  private static final Duration EXHAUSTED_AFTER = Duration.ofSeconds(30);
  private static final Duration STOP_WAIT = Duration.ofSeconds(20);
  private static final int STOP_BEFORE_REDIS = 1;

  private final boolean async;
  private final Duration stopWait;
  private final Duration exhaustedAfter;
  private volatile Workers workers;

  @Autowired
  public AuthBackgroundTasks(@Value("${sairo.auth.background-dispatch:async}") String mode) {
    this(mode, STOP_WAIT, EXHAUSTED_AFTER);
  }

  AuthBackgroundTasks(String mode, Duration stopWait, Duration exhaustedAfter) {
    this.async = !"sync".equals(mode);
    this.stopWait = stopWait;
    this.exhaustedAfter = exhaustedAfter;
    this.workers = new Workers();
  }

  public Slot reserve() {
    Workers current = workers;
    if (!current.slots.tryAcquire()) {
      current.refuse();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    if (current.stopping) {
      current.slots.release();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    return new Slot(current);
  }

  private final class Workers {

    private final Semaphore slots = new Semaphore(CAPACITY);
    private final ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            THREADS,
            THREADS,
            0,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            runnable -> {
              Thread thread = new Thread(runnable, "auth-background");
              thread.setDaemon(true);
              return thread;
            });
    private volatile boolean stopping;
    private Long fullSince;

    private synchronized void refuse() {
      log.warn("AUTH_BACKGROUND_FULL capacity={} stopping={}", CAPACITY, stopping);
      long now = System.nanoTime();
      if (stopping || fullSince == null) {
        fullSince = now;
      } else if (now - fullSince >= exhaustedAfter.toNanos()) {
        log.error("AUTH_BACKGROUND_EXHAUSTED capacity={} threads={}", CAPACITY, THREADS);
        fullSince = now;
      }
    }

    private synchronized void release() {
      slots.release();
      if (slots.availablePermits() >= ROOM_AFTER_EXHAUSTION) {
        fullSince = null;
      }
    }

    private void drop() {
      int running = pool.getActiveCount();
      int waiting = pool.shutdownNow().size();
      slots.release(waiting);
      log.error("AUTH_BACKGROUND_DROPPED waiting={} running={}", waiting, running);
    }
  }

  public final class Slot implements AutoCloseable {

    private final Workers owner;
    private final AtomicBoolean returned = new AtomicBoolean();
    private boolean handedOver;

    private Slot(Workers owner) {
      this.owner = owner;
    }

    public void run(String name, Runnable task) {
      if (!async) {
        runGuarded(name, task);
        return;
      }
      try {
        owner.pool.execute(
            () -> {
              try {
                runGuarded(name, task);
              } finally {
                giveBack();
              }
            });
        handedOver = true;
      } catch (RejectedExecutionException e) {
        log.warn("AUTH_BACKGROUND_REJECTED task={}", name);
        throw BusinessException.rateLimited(AuthRateLimits.RESEND_INTERVAL.toSeconds());
      }
    }

    @Override
    public void close() {
      if (!handedOver) {
        giveBack();
      }
    }

    private void giveBack() {
      if (returned.compareAndSet(false, true)) {
        owner.release();
      }
    }
  }

  private static void runGuarded(String name, Runnable task) {
    try {
      task.run();
    } catch (RuntimeException | Error e) {
      log.error("AUTH_BACKGROUND_FAILED task={} reason={}", name, e.getClass().getSimpleName());
    }
  }

  @Override
  public synchronized void start() {
    if (isRunning()) {
      return;
    }
    if (!terminated(workers.pool)) {
      throw new IllegalStateException("앞서 멈춘 인증 발송이 아직 끝나지 않아 다시 시작할 수 없습니다.");
    }
    workers = new Workers();
  }

  private boolean terminated(ExecutorService pool) {
    try {
      return pool.awaitTermination(stopWait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Override
  public synchronized void stop() {
    if (!isRunning()) {
      return;
    }
    Workers current = workers;
    current.stopping = true;
    try {
      if (!current.slots.tryAcquire(CAPACITY, stopWait.toMillis(), TimeUnit.MILLISECONDS)) {
        current.drop();
      }
    } catch (InterruptedException e) {
      current.drop();
      Thread.currentThread().interrupt();
    }
    current.pool.shutdown();
  }

  @Override
  public boolean isRunning() {
    return !workers.pool.isShutdown();
  }

  @Override
  public int getPhase() {
    return STOP_BEFORE_REDIS;
  }
}
