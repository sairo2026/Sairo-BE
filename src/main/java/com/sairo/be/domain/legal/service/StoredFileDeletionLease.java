package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.LogMasking;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

public final class StoredFileDeletionLease implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(StoredFileDeletionLease.class);
  static final String OFFICE_KEY = "stored-file-deletion-office:";
  private static final String FILE_KEY = "stored-file-deletion:";

  private final Connection connection;
  private final JdbcClient client;

  private StoredFileDeletionLease(Connection connection) {
    this.connection = connection;
    this.client = JdbcClient.create(new SingleConnectionDataSource(connection, true));
  }

  static Optional<StoredFileDeletionLease> tryDelete(JdbcConnectionDetails details, long id) {
    return tryOpen(details, "pg_try_advisory_lock", id);
  }

  static Optional<StoredFileDeletionLease> tryHold(JdbcConnectionDetails details, long id) {
    return tryOpen(details, "pg_try_advisory_lock_shared", id);
  }

  private static Optional<StoredFileDeletionLease> tryOpen(
      JdbcConnectionDetails details, String function, long id) {
    Properties properties = new Properties();
    properties.setProperty("user", details.getUsername());
    properties.setProperty("password", details.getPassword());
    properties.setProperty("connectTimeout", "10");
    properties.setProperty("socketTimeout", "30");
    properties.setProperty("tcpKeepAlive", "true");
    StoredFileDeletionLease lease;
    try {
      lease =
          new StoredFileDeletionLease(
              DriverManager.getConnection(details.getJdbcUrl(), properties));
    } catch (SQLException e) {
      throw new DataAccessResourceFailureException("파일 삭제 잠금 연결을 열지 못했습니다.", e);
    }
    try {
      if (lease.tryLock(function, FILE_KEY + id)) {
        return Optional.of(lease);
      }
    } catch (RuntimeException e) {
      lease.close();
      throw e;
    }
    lease.close();
    return Optional.empty();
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
    }
  }
}
