package com.sairo.be.perf;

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
import java.util.regex.Pattern;
import javax.sql.DataSource;

public final class SqlRecorder {

  public record ParamCall(Method method, Object[] args) {}

  record ExplainSummary(boolean measured, double planningMillis, double executionMillis, String nodes) {}

  private static final Pattern PLAN_NODE =
      Pattern.compile(
          "^\\s*(?:->\\s*)?(?:Parallel )?(Append|Bitmap Heap Scan|Bitmap Index Scan|BitmapOr|BitmapAnd|CTE Scan|Gather Merge|Gather|GroupAggregate|HashAggregate|Hash Join|Index Only Scan|Index Scan|Limit|Memoize|Merge Join|Nested Loop|Result|Seq Scan|Sort|Unique)\\b");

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

    @Override
    public void close() {
      mixedTiming = null;
    }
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
    PerfRequestAttribution.statement(sql, params, nanos);
    MixedTiming timing = mixedTiming;
    if (timing != null) {
      timing.statementExecute.record(nanos);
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
    if (runExplain(dataSource, stat, "EXPLAIN (ANALYZE, BUFFERS) ", lines, false)) {
      return lines;
    }
    lines.add("-- 실측 없이 계획만 남긴다");
    runExplain(dataSource, stat, "EXPLAIN ", lines, false);
    return lines;
  }

  /** Replay the measured synthetic statement with its original binds; export only known facts. */
  static ExplainSummary explainSummary(DataSource dataSource, Stat stat) {
    List<String> lines = new ArrayList<>();
    if (!runExplain(dataSource, stat, "EXPLAIN (ANALYZE, BUFFERS) ", lines, true)) {
      return new ExplainSummary(false, -1, -1, "");
    }
    List<String> nodes = new ArrayList<>();
    double planning = -1;
    double execution = -1;
    for (String line : lines) {
      var node = PLAN_NODE.matcher(line);
      if (node.find()) {
        nodes.add(node.group(1));
      }
      if (line.startsWith("Planning Time: ")) {
        planning = planMillis(line);
      } else if (line.startsWith("Execution Time: ")) {
        execution = planMillis(line);
      }
    }
    return new ExplainSummary(execution >= 0, planning, execution, String.join("|", nodes));
  }

  private static double planMillis(String line) {
    String value = line.substring(line.indexOf(':') + 1).strip();
    return value.matches("[0-9]+(?:\\.[0-9]+)? ms")
        ? Double.parseDouble(value.substring(0, value.length() - 3))
        : -1;
  }

  private static boolean runExplain(
      DataSource dataSource, Stat stat, String prefix, List<String> lines, boolean readOnlyReplay) {
    try (Connection connection = dataSource.getConnection()) {
      boolean autoCommit = connection.getAutoCommit();
      boolean readOnly = connection.isReadOnly();
      if (readOnlyReplay && !readOnly) {
        connection.setReadOnly(true);
      }
      connection.setAutoCommit(false);
      try (PreparedStatement timeout =
              connection.prepareStatement(
                  readOnlyReplay
                      ? "SET LOCAL statement_timeout = '20s'"
                      : "SET LOCAL statement_timeout = '120s'");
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
        if (readOnlyReplay && !readOnly) {
          connection.setReadOnly(false);
        }
      }
    } catch (Exception e) {
      lines.add("EXPLAIN 실패: " + e.getClass().getSimpleName() + " " + e.getMessage());
      return false;
    }
  }
}
