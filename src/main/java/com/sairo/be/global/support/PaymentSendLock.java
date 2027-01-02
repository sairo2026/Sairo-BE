package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@DependsOn({"dataSource", "entityManagerFactory"})
@Component
public class PaymentSendLock implements DisposableBean {

  public static final Duration SEND_ENDS_WITHIN = Duration.ofMinutes(3);

  public static final String BILLING_INVOICE = "payment-send:billing-invoice:";

  public static final String SHARED_LOCKS =
      """
      SELECT (classid::bigint << 32) | objid::bigint FROM pg_locks
       WHERE locktype = 'advisory' AND granted AND objsubid = 1 AND mode = 'ShareLock'
         AND database = (SELECT oid FROM pg_database WHERE datname = current_database())
      """;

  private static final int VALIDATION_SECONDS = 5;
  private static final Duration OPENING_WAIT = Duration.ofSeconds(5);
  private static final Duration FINISH_WAIT = Duration.ofSeconds(90);

  private final JdbcConnectionDetails connectionDetails;
  private final ReentrantLock opening = new ReentrantLock();
  private Session current;
  private int holding;
  private boolean closing;

  public PaymentSendLock(JdbcConnectionDetails connectionDetails) {
    this.connectionDetails = connectionDetails;
  }

  public static String billingInvoice(long invoiceId) {
    return BILLING_INVOICE + invoiceId;
  }

  public static String importSupport(long requestId) {
    return "payment-send:import-support:" + requestId;
  }

  public Held hold(String key) {
    enter();
    boolean held = false;
    try {
      Session session = usableSession();
      if (!session.acquire(key)) {
        log.warn("결제 결과를 확정하는 중이라 결제를 보내지 않습니다.");
        throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
      }
      held = true;
      return new Held(session, key);
    } catch (SQLException e) {
      log.error("결제 전송 잠금을 잡지 못해 결제를 보내지 않습니다. reason={}", e.getSQLState());
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    } finally {
      if (!held) {
        leave();
      }
    }
  }

  private synchronized void enter() {
    if (closing) {
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
    holding++;
  }

  private synchronized void leave() {
    holding--;
    notifyAll();
  }

  private synchronized Session current() {
    return current;
  }

  private Session usableSession() throws SQLException {
    Session known = current();
    if (known != null && known.isAlive()) {
      return known;
    }
    try {
      if (!opening.tryLock(OPENING_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new SQLTransientConnectionException("payment send lock connection is still opening");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new SQLTransientConnectionException("interrupted while opening payment send lock", e);
    }
    try {
      Session latest = current();
      if (latest != null && latest != known && latest.isAlive()) {
        return latest;
      }
      Session opened = new Session(open());
      Session replaced;
      synchronized (this) {
        replaced = current;
        current = opened;
      }
      if (replaced != null) {
        replaced.retire();
      }
      return opened;
    } finally {
      opening.unlock();
    }
  }

  private Connection open() throws SQLException {
    Properties properties = new Properties();
    properties.setProperty("user", connectionDetails.getUsername());
    properties.setProperty("password", connectionDetails.getPassword());
    properties.setProperty("ApplicationName", "sairo-payment-send-lock");
    properties.setProperty("connectTimeout", "5");
    properties.setProperty("loginTimeout", "10");
    properties.setProperty("socketTimeout", "10");
    properties.setProperty("tcpKeepAlive", "true");
    return DriverManager.getConnection(connectionDetails.getJdbcUrl(), properties);
  }

  private void retire(Session session) {
    synchronized (this) {
      if (current == session) {
        current = null;
      }
    }
    session.retire();
  }

  @Override
  public void destroy() {
    Session last;
    synchronized (this) {
      closing = true;
      long deadline = System.nanoTime() + FINISH_WAIT.toNanos();
      try {
        while (holding > 0) {
          long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
          if (remaining <= 0) {
            log.error("보내는 중인 결제가 끝나지 않아 전송 잠금을 풀지 않고 종료합니다. count={}", holding);
            return;
          }
          wait(remaining);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
      last = current;
      current = null;
    }
    if (last != null) {
      last.retire();
    }
  }

  private static final class Session {

    private final Connection connection;
    private int holders;
    private boolean retired;

    private Session(Connection connection) {
      this.connection = connection;
    }

    private synchronized boolean isAlive() {
      try {
        return connection.isValid(VALIDATION_SECONDS);
      } catch (SQLException e) {
        return false;
      }
    }

    private synchronized boolean acquire(String key) throws SQLException {
      boolean acquired = call("SELECT pg_try_advisory_lock_shared(hashtextextended(?, 0))", key);
      if (acquired) {
        holders++;
      }
      return acquired;
    }

    private synchronized boolean release(String key) {
      boolean released = false;
      try {
        released = call("SELECT pg_advisory_unlock_shared(hashtextextended(?, 0))", key);
      } catch (SQLException e) {
        log.warn("결제 전송 잠금을 풀지 못했습니다. reason={}", e.getSQLState());
      }
      holders--;
      closeWhenUnused();
      return released;
    }

    private synchronized void retire() {
      retired = true;
      closeWhenUnused();
    }

    private boolean call(String sql, String key) throws SQLException {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, key);
        try (ResultSet row = statement.executeQuery()) {
          row.next();
          return row.getBoolean(1);
        }
      }
    }

    private void closeWhenUnused() {
      if (!retired || holders > 0) {
        return;
      }
      try {
        connection.close();
      } catch (SQLException e) {
        log.warn("결제 전송 잠금 접속을 닫지 못했습니다. reason={}", e.getSQLState());
      }
    }
  }

  public final class Held implements AutoCloseable {

    private final Session session;
    private final String key;

    private Held(Session session, String key) {
      this.session = session;
      this.key = key;
    }

    public void requireStillHeld() {
      if (!session.isAlive()) {
        log.warn("결제 전송 잠금 접속이 끊겨 결제를 보내지 않습니다.");
        throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
      }
    }

    @Override
    public void close() {
      try {
        if (!session.release(key)) {
          retire(session);
        }
      } finally {
        leave();
      }
    }
  }
}
