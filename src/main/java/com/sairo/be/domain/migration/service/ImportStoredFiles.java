package com.sairo.be.domain.migration.service;

import com.sairo.be.global.port.ObjectStorage;
import java.time.Duration;
import java.util.Iterator;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class ImportStoredFiles implements DisposableBean {

  private static final Duration FIRST_CHECK = Duration.ofSeconds(10);
  private static final Duration NEXT_CHECK = Duration.ofMinutes(1);

  private record Uncertain(String key, String transactionId) {}

  private final ObjectStorage storage;
  private final JdbcClient jdbc;
  private final Queue<Uncertain> uncertain = new ConcurrentLinkedQueue<>();
  private final ScheduledThreadPoolExecutor worker;

  public ImportStoredFiles(ObjectStorage storage, JdbcClient jdbc) {
    this.storage = storage;
    this.jdbc = jdbc;
    this.worker =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable, "import-stored-files");
              thread.setDaemon(true);
              return thread;
            });
  }

  PendingImportFile pending(String key) {
    return new PendingImportFile(
        () -> storage.delete(key),
        () -> jdbc.sql("SELECT CAST(pg_current_xact_id() AS text)").query(String.class).single(),
        transactionId -> keep(new Uncertain(key, transactionId)));
  }

  private void keep(Uncertain file) {
    uncertain.add(file);
    log.warn("저장 결과를 확인할 수 없어 올린 파일을 지우지 않고 다시 확인합니다.");
    schedule(FIRST_CHECK);
  }

  private void schedule(Duration delay) {
    try {
      worker.schedule(this::recheckAndRepeat, delay.toMillis(), TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException stopped) {
      log.warn("서버를 끄는 중이라 저장 결과를 다시 확인하지 못했습니다.");
    }
  }

  private void recheckAndRepeat() {
    if (recheck() > 0) {
      schedule(NEXT_CHECK);
    }
  }

  synchronized int recheck() {
    for (Iterator<Uncertain> files = uncertain.iterator(); files.hasNext(); ) {
      Uncertain file = files.next();
      try {
        Optional<String> result = resultOf(file.transactionId());
        if (result.filter("in progress"::equals).isPresent()) {
          continue;
        }
        if (result.filter("aborted"::equals).isPresent()) {
          storage.delete(file.key());
        } else if (result.isEmpty()) {
          log.warn("저장 결과가 오래되어 알 수 없어 올린 파일을 남겼습니다.");
        }
        files.remove();
      } catch (RuntimeException exception) {
        log.warn(
            "올린 파일의 저장 결과를 다시 확인하지 못했습니다. failureType={}", exception.getClass().getSimpleName());
      }
    }
    return uncertain.size();
  }

  private Optional<String> resultOf(String transactionId) {
    return jdbc.sql("SELECT coalesce(pg_xact_status(CAST(:id AS xid8)), '')")
        .param("id", transactionId)
        .query(String.class)
        .optional()
        .filter(result -> !result.isEmpty());
  }

  @Override
  public void destroy() {
    worker.shutdownNow();
    int left = uncertain.isEmpty() ? 0 : recheck();
    if (left > 0) {
      log.error("저장 결과를 확인하지 못한 가져오기 파일이 남았습니다. count={}", left);
    }
  }
}
