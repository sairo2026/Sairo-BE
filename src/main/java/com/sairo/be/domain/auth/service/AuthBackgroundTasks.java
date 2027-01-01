package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.BusinessException;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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

  static final int CAPACITY = 202;
  static final long RETRY_AFTER_SECONDS = 30;
  private static final int THREADS = 2;
  private static final int THREADS_WHILE_STOPPING = 8;
  private static final Duration STOP_WAIT = Duration.ofSeconds(20);
  private static final int STOP_BEFORE_REDIS = 1;

  private final boolean async;
  private final Duration stopWait;
  private volatile Workers workers = new Workers();

  @Autowired
  public AuthBackgroundTasks(@Value("${sairo.auth.background-dispatch:async}") String mode) {
    this(mode, STOP_WAIT);
  }

  AuthBackgroundTasks(String mode, Duration stopWait) {
    this.async = !"sync".equals(mode);
    this.stopWait = stopWait;
  }

  public Slot reserve() {
    Workers current = workers;
    if (!current.slots.tryAcquire()) {
      log.warn("AUTH_BACKGROUND_FULL capacity={} stopping={}", CAPACITY, current.stopping);
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    if (current.stopping) {
      current.slots.release();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    return new Slot(current);
  }

  private static final class Workers {

    private final Semaphore slots = new Semaphore(CAPACITY);
    private final ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            THREADS,
            THREADS_WHILE_STOPPING,
            0,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            runnable -> {
              Thread thread = new Thread(runnable, "auth-background");
              thread.setDaemon(true);
              return thread;
            });
    private volatile boolean stopping;
  }

  public final class Slot implements AutoCloseable {

    private final Workers owner;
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
                owner.slots.release();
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
        handedOver = true;
        owner.slots.release();
      }
    }
  }

  private static void runGuarded(String name, Runnable task) {
    try {
      task.run();
    } catch (RuntimeException e) {
      log.error("AUTH_BACKGROUND_FAILED task={} reason={}", name, e.getClass().getSimpleName());
    }
  }

  @Override
  public synchronized void start() {
    if (!isRunning()) {
      workers = new Workers();
    }
  }

  @Override
  public synchronized void stop() {
    if (!isRunning()) {
      return;
    }
    Workers current = workers;
    current.stopping = true;
    current.pool.setCorePoolSize(THREADS_WHILE_STOPPING);
    try {
      if (!current.slots.tryAcquire(CAPACITY, stopWait.toMillis(), TimeUnit.MILLISECONDS)) {
        drop(current.pool);
      }
    } catch (InterruptedException e) {
      drop(current.pool);
      Thread.currentThread().interrupt();
    }
    current.pool.shutdown();
  }

  private static void drop(ThreadPoolExecutor pool) {
    int running = pool.getActiveCount();
    int waiting = pool.shutdownNow().size();
    log.error("AUTH_BACKGROUND_DROPPED waiting={} running={}", waiting, running);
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
