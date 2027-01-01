package com.sairo.be.domain.migration.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 파일은 쓰지 않기로 했거나 커밋을 시작하기 전에 되돌린 때만 회수한다. 커밋을 시작했으면 파일을 참조하는 행이 남았을 수 있다. */
@Slf4j
final class PendingImportFile implements TransactionSynchronization, AutoCloseable {
  private final Runnable delete;
  private boolean bound;
  private boolean unused;
  private boolean committing;

  PendingImportFile(Runnable delete) {
    this.delete = delete;
  }

  void bind() {
    if (bound || !TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("가져오기 파일을 등록할 트랜잭션을 확인할 수 없습니다.");
    }
    TransactionSynchronizationManager.registerSynchronization(this);
    bound = true;
  }

  void discard() {
    unused = true;
  }

  @Override
  public void beforeCommit(boolean readOnly) {
    committing = true;
  }

  @Override
  public void afterCompletion(int status) {
    if (unused || (status == STATUS_ROLLED_BACK && !committing)) {
      delete.run();
    } else if (status != STATUS_COMMITTED) {
      log.warn("저장 결과를 확인할 수 없어 올린 파일을 지우지 않고 남겼습니다.");
    }
  }

  @Override
  public void close() {
    if (!bound) {
      delete.run();
    }
  }
}
