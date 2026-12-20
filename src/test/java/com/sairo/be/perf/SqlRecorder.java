package com.sairo.be.perf;

import com.sairo.be.global.error.TraceIds;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;
import org.slf4j.MDC;

public final class SqlRecorder {

  public record ParamCall(Method method, Object[] args) {}

  public static final class Stat {
    public final String sql;
    public long count;
    public long totalNanos;
    public long maxNanos;
    public List<ParamCall> slowestParams = List.of();

    Stat(String sql) {
      this.sql = sql;
    }

    public double totalMillis() {
      return totalNanos / 1_000_000.0;
    }

    public double maxMillis() {
      return maxNanos / 1_000_000.0;
    }
  }

  public static final class Scenario {
    public final String name;
    final Map<String, Stat> stats = new ConcurrentHashMap<>();

    Scenario(String name) {
      this.name = name;
    }

    public long statementCount() {
      return stats.values().stream().mapToLong(s -> s.count).sum();
    }

    public List<Stat> byTotalTime() {
      List<Stat> list = new ArrayList<>(stats.values());
      list.sort(Comparator.comparingLong((Stat s) -> s.totalNanos).reversed());
      return list;
    }
  }

  private static volatile Scenario current;
  private static volatile MixedTiming mixedTiming;

  private SqlRecorder() {}

  static final class Timing {
    private final LongAdder calls = new LongAdder();
    private final LongAdder totalNanos = new LongAdder();
    private final LongAccumulator maxNanos = new LongAccumulator(Long::max, 0);

    void record(long nanos) {
      calls.increment();
      totalNanos.add(nanos);
      maxNanos.accumulate(nanos);
    }

    String csv(String operation) {
      return String.format(
          java.util.Locale.ROOT,
          "%s,%d,%.3f,%.3f%n",
          operation,
          calls.sum(),
          totalNanos.sum() / 1_000_000.0,
          maxNanos.get() / 1_000_000.0);
    }
  }

  static final class MixedTiming implements AutoCloseable {
    final Timing connectionAcquire = new Timing();
    final Timing statementExecute = new Timing();
    final Map<String, RequestTiming> requests = new ConcurrentHashMap<>();

    void recordConnection(long nanos) {
      connectionAcquire.record(nanos);
      RequestTiming request = request();
      if (request != null) {
        request.connectionAcquire.record(nanos);
      }
    }

    void recordStatement(long nanos) {
      statementExecute.record(nanos);
      RequestTiming request = request();
      if (request != null) {
        request.statementExecute.record(nanos);
      }
    }

    private RequestTiming request() {
      String trace = MDC.get(TraceIds.MDC_KEY);
      return trace == null ? null : requests.get(trace);
    }

    String traceCsv() {
      StringBuilder csv =
          new StringBuilder(
              "trace_id,epoch_ms,server_ms,acquire_count,acquire_total_ms,acquire_max_ms,sql_count,sql_total_ms,sql_max_ms\n");
      requests.forEach(
          (trace, request) ->
              csv.append(
                  String.format(
                      java.util.Locale.ROOT,
                      "%s,%d,%.3f,%d,%.3f,%.3f,%d,%.3f,%.3f%n",
                      trace,
                      request.epochMillis,
                      request.nanos / 1e6,
                      request.connectionAcquire.calls.sum(),
                      request.connectionAcquire.totalNanos.sum() / 1e6,
                      request.connectionAcquire.maxNanos.get() / 1e6,
                      request.statementExecute.calls.sum(),
                      request.statementExecute.totalNanos.sum() / 1e6,
                      request.statementExecute.maxNanos.get() / 1e6)));
      return csv.toString();
    }

    @Override
    public void close() {
      mixedTiming = null;
    }
  }

  static final class RequestTiming {
    final long epochMillis = System.currentTimeMillis();
    final Timing connectionAcquire = new Timing();
    final Timing statementExecute = new Timing();
    volatile long nanos;
  }

  static MixedTiming beginMixedTiming() {
    MixedTiming timing = new MixedTiming();
    mixedTiming = timing;
    return timing;
  }

  static MixedTiming mixedTiming() {
    return mixedTiming;
  }

  public static Scenario begin(String name) {
    Scenario scenario = new Scenario(name);
    current = scenario;
    return scenario;
  }

  public static void end() {
    current = null;
  }

  static void record(String sql, List<ParamCall> params, long nanos) {
    MixedTiming timing = mixedTiming;
    if (timing != null) {
      timing.recordStatement(nanos);
    }
    Scenario scenario = current;
    if (scenario == null || sql == null) {
      return;
    }
    Stat stat = scenario.stats.computeIfAbsent(sql, Stat::new);
    synchronized (stat) {
      stat.count++;
      stat.totalNanos += nanos;
      if (nanos > stat.maxNanos) {
        stat.maxNanos = nanos;
        stat.slowestParams = List.copyOf(params);
      }
    }
  }

  public static boolean explainable(String sql) {
    String text = sql.stripLeading().toLowerCase();
    if (!(text.startsWith("select") || text.startsWith("with"))) {
      return false;
    }
    return !text.contains("for update")
        && !text.contains(" insert ")
        && !text.contains(" update ")
        && !text.contains(" delete ")
        && !text.contains("nextval")
        && !text.contains("pg_advisory");
  }

  public static List<String> explain(DataSource dataSource, Stat stat) {
    List<String> lines = new ArrayList<>();
    if (runExplain(dataSource, stat, "EXPLAIN (ANALYZE, BUFFERS) ", lines)) {
      return lines;
    }
    lines.add("-- 실측 없이 계획만 남긴다");
    runExplain(dataSource, stat, "EXPLAIN ", lines);
    return lines;
  }

  private static boolean runExplain(
      DataSource dataSource, Stat stat, String prefix, List<String> lines) {
    try (Connection connection = dataSource.getConnection()) {
      boolean autoCommit = connection.getAutoCommit();
      connection.setAutoCommit(false);
      try (PreparedStatement timeout =
              connection.prepareStatement("SET LOCAL statement_timeout = '120s'");
          PreparedStatement ps = connection.prepareStatement(prefix + stat.sql)) {
        timeout.execute();
        for (ParamCall call : stat.slowestParams) {
          call.method().invoke(ps, call.args());
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            lines.add(rs.getString(1));
          }
        }
        return true;
      } finally {
        connection.rollback();
        connection.setAutoCommit(autoCommit);
      }
    } catch (Exception e) {
      lines.add("EXPLAIN 실패: " + e.getClass().getSimpleName() + " " + e.getMessage());
      return false;
    }
  }
}
