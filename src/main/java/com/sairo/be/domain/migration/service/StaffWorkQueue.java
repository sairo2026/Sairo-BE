package com.sairo.be.domain.migration.service;

import com.sairo.be.global.support.LogMasking;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class StaffWorkQueue {

  static final int CAPACITY = 1_000;

  private final String name;
  private final ImportJobExecutor inline;
  private final ExecutorService worker;
  private final Set<Long> waiting = ConcurrentHashMap.newKeySet();

  StaffWorkQueue(String name, ImportJobExecutor importExecutor) {
    this.name = name;
    this.inline = importExecutor instanceof SynchronousImportJobExecutor ? importExecutor : null;
    this.worker =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(CAPACITY),
            runnable -> {
              Thread thread = new Thread(runnable, name);
              thread.setDaemon(true);
              return thread;
            });
  }

  void submit(long id, BooleanSupplier step) {
    if (!waiting.add(id)) {
      return;
    }
    boolean accepted =
        execute(
            id,
            () -> {
              waiting.remove(id);
              run(id, step);
            });
    if (!accepted) {
      waiting.remove(id);
    }
  }

  private void run(long id, BooleanSupplier step) {
    boolean more = false;
    try {
      more = step.getAsBoolean();
    } catch (RuntimeException exception) {
      log.error(
          "직원 작업이 중단됐습니다. 잠시 뒤 이어서 처리합니다. work={} id={} failureType={} sqlState={}",
          name,
          id,
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
    }
    if (more) {
      execute(id, () -> run(id, step));
    }
  }

  private boolean execute(long id, Runnable task) {
    if (inline != null) {
      inline.submit(task);
      return true;
    }
    try {
      worker.execute(task);
      return true;
    } catch (RejectedExecutionException exception) {
      log.warn("직원 작업을 지금 받지 못해 다음 주기에 이어서 처리합니다. work={} id={}", name, id);
      return false;
    }
  }

  void shutdown() {
    worker.shutdown();
  }
}
