package com.sairo.be.domain.migration.service;

import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 파일은 쓰지 않기로 했거나 커밋을 시작하기 전에 되돌린 때만 회수한다. 커밋을 시작했으면 결과를 확인한 뒤 정한다. */
final class PendingImportFile implements TransactionSynchronization, AutoCloseable {
  private final Runnable delete;
  private final Supplier<String> currentTransaction;
  private final Consumer<String> keepUncertain;
  private String transactionId;
  private boolean bound;
  private boolean unused;
  private boolean committing;

  PendingImportFile(
      Runnable delete, Supplier<String> currentTransaction, Consumer<String> keepUncertain) {
    this.delete = delete;
    this.currentTransaction = currentTransaction;
    this.keepUncertain = keepUncertain;
  }

  void bind() {
    if (bound || !TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("가져오기 파일을 등록할 트랜잭션을 확인할 수 없습니다.");
    }
    TransactionSynchronizationManager.registerSynchronization(this);
    bound = true;
    transactionId = currentTransaction.get();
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
      keepUncertain.accept(transactionId);
    }
  }

  @Override
  public void close() {
    if (!bound) {
      delete.run();
    }
  }
}
