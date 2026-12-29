package com.sairo.be.domain.auth.service;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class AuthBackgroundTasks implements SmartLifecycle {

  private static final int THREADS = 2;
  private static final int QUEUE_LIMIT = 200;
  private static final long STOP_WAIT_SECONDS = 10;
  private static final int STOP_BEFORE_REDIS = 1;

  private final boolean async;
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(
          THREADS,
          THREADS,
          0,
          TimeUnit.SECONDS,
          new LinkedBlockingQueue<>(QUEUE_LIMIT),
          runnable -> {
            Thread thread = new Thread(runnable, "auth-background");
            thread.setDaemon(true);
            return thread;
          });

  public AuthBackgroundTasks(@Value("${sairo.auth.background-dispatch:async}") String mode) {
    this.async = !"sync".equals(mode);
  }

  public void run(String name, Runnable task) {
    if (!async) {
      runGuarded(name, task);
      return;
    }
    try {
      pool.execute(() -> runGuarded(name, task));
    } catch (RejectedExecutionException e) {
      log.error("AUTH_BACKGROUND_REJECTED task={}", name);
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
  public void start() {}

  @Override
  public void stop() {
    pool.shutdown();
    try {
      if (!pool.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS)) {
        drop();
      }
    } catch (InterruptedException e) {
      drop();
      Thread.currentThread().interrupt();
    }
  }

  private void drop() {
    int running = pool.getActiveCount();
    int waiting = pool.shutdownNow().size();
    log.error("AUTH_BACKGROUND_DROPPED waiting={} running={}", waiting, running);
  }

  @Override
  public boolean isRunning() {
    return !pool.isShutdown();
  }

  @Override
  public int getPhase() {
    return STOP_BEFORE_REDIS;
  }
}
