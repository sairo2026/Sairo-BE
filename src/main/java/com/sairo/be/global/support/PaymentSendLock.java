package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class PaymentSendLock implements DisposableBean {

  private static final String LOCK_NOT_AVAILABLE = "55P03";
  private static final int VALIDATION_SECONDS = 2;

  private final JdbcConnectionDetails connectionDetails;
  private Connection connection;

  public PaymentSendLock(JdbcConnectionDetails connectionDetails) {
    this.connectionDetails = connectionDetails;
  }

  public static String billingInvoice(long invoiceId) {
    return "payment-send:billing-invoice:" + invoiceId;
  }

  public static String importSupport(long requestId) {
    return "payment-send:import-support:" + requestId;
  }

  public synchronized Held hold(String key) {
    try {
      Connection current = connected();
      execute(current, "SELECT pg_advisory_lock_shared(hashtextextended(?, 0))", key);
      return new Held(current, key);
    } catch (SQLException e) {
      if (!LOCK_NOT_AVAILABLE.equals(e.getSQLState())) {
        disconnect();
      }
      log.error("결제 전송 잠금을 잡지 못해 결제를 보내지 않습니다. reason={}", e.getSQLState());
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
  }

  private synchronized void release(Connection holder, String key) {
    if (holder != connection) {
      return;
    }
    try {
      execute(holder, "SELECT pg_advisory_unlock_shared(hashtextextended(?, 0))", key);
    } catch (SQLException e) {
      log.warn("결제 전송 잠금을 풀지 못해 전용 접속을 닫습니다. reason={}", e.getSQLState());
      disconnect();
    }
  }

  private Connection connected() throws SQLException {
    if (connection != null && connection.isValid(VALIDATION_SECONDS)) {
      return connection;
    }
    disconnect();
    Properties properties = new Properties();
    properties.setProperty("user", connectionDetails.getUsername());
    properties.setProperty("password", connectionDetails.getPassword());
    properties.setProperty("ApplicationName", "sairo-payment-send-lock");
    properties.setProperty("connectTimeout", "5");
    properties.setProperty("socketTimeout", "10");
    properties.setProperty("tcpKeepAlive", "true");
    Connection opened = DriverManager.getConnection(connectionDetails.getJdbcUrl(), properties);
    try (Statement statement = opened.createStatement()) {
      statement.execute("SET lock_timeout = '5s'");
    } catch (SQLException e) {
      opened.close();
      throw e;
    }
    connection = opened;
    return opened;
  }

  private static void execute(Connection connection, String sql, String key) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, key);
      statement.execute();
    }
  }

  private void disconnect() {
    Connection closing = connection;
    connection = null;
    if (closing == null) {
      return;
    }
    try {
      closing.close();
    } catch (SQLException e) {
      log.warn("결제 전송 잠금 접속을 닫지 못했습니다. reason={}", e.getSQLState());
    }
  }

  @Override
  public synchronized void destroy() {
    disconnect();
  }

  public final class Held implements AutoCloseable {

    private final Connection holder;
    private final String key;

    private Held(Connection holder, String key) {
      this.holder = holder;
      this.key = key;
    }

    @Override
    public void close() {
      release(holder, key);
    }
  }
}
