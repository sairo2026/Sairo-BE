package com.sairo.be.support;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;

public final class ConnectionPoolSnapshot {

  private static final int FRAMES = 14;
  private static final Predicate<StackTraceElement> DB_WORK =
      frame ->
          frame.getClassName().startsWith("com.sairo.be.")
              || frame.getClassName().startsWith("com.zaxxer.hikari.")
              || frame.getClassName().startsWith("org.postgresql.");

  private ConnectionPoolSnapshot() {}

  public static String take(DataSource dataSource, JdbcConnectionDetails details) {
    StringBuilder report = new StringBuilder("POOL_SNAPSHOT\n");
    pool(report, dataSource);
    sessions(report, details);
    threads(report);
    String text = report.toString();
    PrintStream console =
        new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
    console.println(text);
    return text;
  }

  private static void pool(StringBuilder report, DataSource dataSource) {
    try {
      HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
      HikariPoolMXBean pool = hikari.getHikariPoolMXBean();
      report
          .append("pool max=")
          .append(hikari.getMaximumPoolSize())
          .append(" total=")
          .append(pool.getTotalConnections())
          .append(" active=")
          .append(pool.getActiveConnections())
          .append(" idle=")
          .append(pool.getIdleConnections())
          .append(" waiting=")
          .append(pool.getThreadsAwaitingConnection());
      Field poolField = HikariDataSource.class.getDeclaredField("pool");
      poolField.setAccessible(true);
      Object hikariPool = poolField.get(hikari);
      Field adderField = hikariPool.getClass().getDeclaredField("addConnectionExecutor");
      adderField.setAccessible(true);
      ThreadPoolExecutor adder = (ThreadPoolExecutor) adderField.get(hikariPool);
      report
          .append(" adderActive=")
          .append(adder.getActiveCount())
          .append(" adderQueued=")
          .append(adder.getQueue().size())
          .append('\n');
    } catch (SQLException | ReflectiveOperationException e) {
      report.append(" pool read failed ").append(e.getClass().getSimpleName()).append('\n');
    }
  }

  private static void sessions(StringBuilder report, JdbcConnectionDetails details) {
    try (Connection connection =
            DriverManager.getConnection(
                details.getJdbcUrl(), details.getUsername(), details.getPassword());
        Statement statement = connection.createStatement();
        ResultSet row =
            statement.executeQuery(
                "SELECT pid, state, coalesce(wait_event_type, '-') || '/' || coalesce(wait_event,"
                    + " '-') AS waiting, coalesce(round(extract(epoch FROM clock_timestamp() -"
                    + " xact_start)::numeric, 1)::text, '-') AS open_seconds,"
                    + " pg_blocking_pids(pid)::text AS blocked_by, left(regexp_replace(query,"
                    + " '\\s+', ' ', 'g'), 120) AS query FROM pg_stat_activity WHERE datname ="
                    + " current_database() AND pid <> pg_backend_pid() ORDER BY backend_start")) {
      while (row.next()) {
        report
            .append("session pid=")
            .append(row.getInt("pid"))
            .append(" state=")
            .append(row.getString("state"))
            .append(" wait=")
            .append(row.getString("waiting"))
            .append(" open=")
            .append(row.getString("open_seconds"))
            .append("s blockedBy=")
            .append(row.getString("blocked_by"))
            .append(" query=")
            .append(row.getString("query"))
            .append('\n');
      }
    } catch (SQLException e) {
      report.append("sessions read failed sqlState=").append(e.getSQLState()).append('\n');
    }
  }

  private static void threads(StringBuilder report) {
    for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
      StackTraceElement[] stack = entry.getValue();
      if (entry.getKey() == Thread.currentThread() || Arrays.stream(stack).noneMatch(DB_WORK)) {
        continue;
      }
      report
          .append("thread ")
          .append(entry.getKey().getName())
          .append(' ')
          .append(entry.getKey().getState())
          .append('\n');
      Arrays.stream(stack)
          .limit(FRAMES)
          .forEach(frame -> report.append("    ").append(frame).append('\n'));
    }
  }
}
