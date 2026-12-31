package com.sairo.be.domain.migration.service;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 파일은 트랜잭션 시작 실패나 확정된 롤백 때만 회수한다. 커밋 응답이 없으면 배치가 파일을 참조할 수 있다. */
final class PendingImportFile implements TransactionSynchronization, AutoCloseable {
  private final Runnable delete;
  private boolean bound;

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

  @Override
  public void afterCompletion(int status) {
    if (status == STATUS_ROLLED_BACK) {
      delete.run();
    }
  }

  @Override
  public void close() {
    if (!bound) {
      delete.run();
    }
  }
}
