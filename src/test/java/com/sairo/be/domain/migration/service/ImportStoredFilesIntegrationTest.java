package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.support.IntegrationTest;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ImportStoredFilesIntegrationTest {

  private static final byte[] CONTENT = {1};

  @Autowired private JdbcClient jdbc;
  @Autowired private TransactionTemplate transactions;

  private final InMemoryObjectStorage storage = new InMemoryObjectStorage();

  private void loseResult(ImportStoredFiles files, String key, boolean commit) {
    storage.put(key, CONTENT, "text/csv");
    var file = files.pending(key);
    transactions.executeWithoutResult(
        status -> {
          file.bind();
          assertThat(
                  CompletableFuture.supplyAsync(
                          () -> {
                            file.beforeCommit(false);
                            file.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);
                            return files.recheck();
                          })
                      .join())
              .isOne();
          assertThat(storage.find(key)).isPresent();
          if (!commit) {
            status.setRollbackOnly();
          }
        });
  }

  @Test
  void 결과를_모르면_진행_중에는_기다리고_확정됐으면_남기고_되돌려졌으면_지운다() {
    var files = new ImportStoredFiles(storage, jdbc);
    try {
      loseResult(files, "synthetic/committed", true);
      assertThat(files.recheck()).isZero();
      assertThat(storage.find("synthetic/committed")).isPresent();

      loseResult(files, "synthetic/rolled-back", false);
      files.recheck();
      assertThat(files.recheck()).isZero();
      assertThat(storage.find("synthetic/rolled-back")).isEmpty();
      assertThat(storage.find("synthetic/committed")).isPresent();
    } finally {
      files.destroy();
    }
  }

  @Test
  void 데이터베이스에_물어보지_못하는_동안에는_지우지_않고_확인할_목록에_남긴다() {
    JdbcClient down = mock();
    doThrow(new DataAccessResourceFailureException("down")).when(down).sql(anyString());
    var files = new ImportStoredFiles(storage, down);
    storage.put("synthetic/unknown", CONTENT, "text/csv");
    var file = files.pending("synthetic/unknown");
    file.beforeCommit(false);
    file.afterCompletion(TransactionSynchronization.STATUS_UNKNOWN);

    assertThat(files.recheck()).isOne();
    assertThat(storage.find("synthetic/unknown")).isPresent();
    files.destroy();
    assertThat(storage.find("synthetic/unknown")).isPresent();
  }

  @Test
  void 확정하기_전에_되돌리면_바로_지운다() {
    var files = new ImportStoredFiles(storage, jdbc);
    storage.put("synthetic/refused", CONTENT, "text/csv");
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      files.pending("synthetic/refused").bind();
                      throw new IllegalStateException("refused");
                    }));
    assertThat(storage.find("synthetic/refused")).isEmpty();
    assertThat(files.recheck()).isZero();
    files.destroy();
  }
}
