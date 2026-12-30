package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.LogMasking;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

public final class StoredFileDeletionLease implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(StoredFileDeletionLease.class);
  static final String OFFICE_KEY = "stored-file-deletion-office:";
  static final String FILE_KEY = "stored-file-deletion:";

  static final class UnavailableException extends DataAccessResourceFailureException {

    private UnavailableException(Throwable cause) {
      super("파일 삭제 잠금 연결을 쓸 수 없습니다.", cause);
    }
  }

  record Attempt(boolean connected, StoredFileDeletionLease lease) {}

  private static final Semaphore SLOT = new Semaphore(1);

  private final Connection connection;
  private final JdbcClient client;

  private StoredFileDeletionLease(Connection connection) {
    this.connection = connection;
    this.client = JdbcClient.create(new SingleConnectionDataSource(connection, true));
  }

  static Attempt tryOpen(JdbcConnectionDetails details, long id) {
    Properties properties = new Properties();
    properties.setProperty("user", details.getUsername());
    properties.setProperty("password", details.getPassword());
    properties.setProperty("connectTimeout", "10");
    properties.setProperty("socketTimeout", "30");
    properties.setProperty("tcpKeepAlive", "true");
    if (!SLOT.tryAcquire()) {
      return new Attempt(false, null);
    }
    StoredFileDeletionLease lease;
    try {
      lease =
          new StoredFileDeletionLease(
              DriverManager.getConnection(details.getJdbcUrl(), properties));
    } catch (SQLException e) {
      SLOT.release();
      throw new UnavailableException(e);
    }
    try {
      if (lease.tryLock("pg_try_advisory_lock", FILE_KEY + id)) {
        return new Attempt(true, lease);
      }
    } catch (RuntimeException e) {
      lease.close();
      throw new UnavailableException(e);
    }
    lease.close();
    return new Attempt(true, null);
  }

  boolean tryShareOffice(Long officeId) {
    return officeId == null || tryLock("pg_try_advisory_lock_shared", OFFICE_KEY + officeId);
  }

  JdbcClient client() {
    return client;
  }

  private boolean tryLock(String function, String key) {
    return client
        .sql("SELECT " + function + "(hashtextextended(:key, 0))")
        .param("key", key)
        .query(Boolean.class)
        .single();
  }

  @Override
  public void close() {
    try (Connection closing = connection;
        Statement statement = closing.createStatement()) {
      statement.execute("SELECT pg_advisory_unlock_all()");
    } catch (SQLException e) {
      log.warn("STORED_FILE_DELETION_LEASE_CLOSE_FAILED sqlState={}", LogMasking.sqlState(e));
    } finally {
      SLOT.release();
    }
  }
}
