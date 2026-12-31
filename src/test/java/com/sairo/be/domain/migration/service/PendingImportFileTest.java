package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class PendingImportFileTest {
  @Test
  void noTransactionRemovesTheStagedObject() {
    var calls = new AtomicInteger();
    try (var file = new PendingImportFile(calls::incrementAndGet)) {
      assertThatIllegalStateException().isThrownBy(file::bind);
    }
    assertThat(calls.get()).isOne();
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        TransactionSynchronization.STATUS_ROLLED_BACK,
        TransactionSynchronization.STATUS_COMMITTED,
        TransactionSynchronization.STATUS_UNKNOWN
      })
  void anExceptionAloneDoesNotProveRollback(int result) {
    var calls = new AtomicInteger();
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatIllegalStateException()
          .isThrownBy(
              () -> {
                try (var file = new PendingImportFile(calls::incrementAndGet)) {
                  file.bind();
                  throw new IllegalStateException("no response");
                }
              });
      assertThat(calls.get()).isZero();
      var callbacks = TransactionSynchronizationManager.getSynchronizations();
      assertThat(callbacks).hasSize(1);
      callbacks.getFirst().afterCompletion(result);
      assertThat(calls.get())
          .isEqualTo(result == TransactionSynchronization.STATUS_ROLLED_BACK ? 1 : 0);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }
}
