package com.sairo.be.perf;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Synthetic request timings and sanitized plans. SQL and parameters stay in memory. */
final class PerfRequestAttribution {
  static final String HEADER = "X-Sairo-Perf-Attribution";
  static final String MEDIUM_CUSTOMER = "medium-customer-keyword-few";
  static final String MAIN_PREVIEW = "main-preview-page-zero";
  static final String OFFICE_PREVIEW = "office-preview-page-zero";
  static final String SWEEP = "sweep";
  static final String WORKER = "worker";
  static final String PREVIEW = "preview-driver";

  private static final boolean ENABLED = "true".equals(System.getenv("PERF_REQUEST_ATTRIBUTION"));
  private static final long JDBC_CALLER_MIN_NANOS = 25_000_000;
  private static final String CUSTOMER_READ_PREFIX =
      "com.sairo.be.domain.customer.repository.CustomerReadRepository.";
  private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
  private static final List<GarbageCollectorMXBean> COLLECTORS =
      ENABLED ? ManagementFactory.getGarbageCollectorMXBeans() : List.of();
  private static final StackWalker CALL_STACK = StackWalker.getInstance();
  private static final Path CPU_STAT = ENABLED ? cpuStatPath() : null;
  private static final Queue<String> ROWS = new ConcurrentLinkedQueue<>();
  private static final Queue<ReplaySample> REPLAYS = new ConcurrentLinkedQueue<>();
  private static final AtomicLong MAIN_PREVIEW_START = new AtomicLong(Long.MAX_VALUE);
  private static final AtomicLong MAIN_PREVIEW_END = new AtomicLong(Long.MIN_VALUE);
  private static final ThreadLocal<Probe> ACTIVE = new ThreadLocal<>();
  private static final AtomicLong IDs = new AtomicLong();

  static {
    if (ENABLED && THREADS.isThreadContentionMonitoringSupported()) {
      THREADS.setThreadContentionMonitoringEnabled(true);
    }
  }

  private PerfRequestAttribution() {}

  static boolean enabled() {
    return ENABLED;
  }

  static void mark(MockHttpServletRequestBuilder request, String route, String source) {
    if (ENABLED) {
      request.header(
          HEADER,
          route + ":" + source + ":" + IDs.incrementAndGet() + ":" + System.currentTimeMillis());
    }
  }

  static Filter filter() {
    return (request, response, chain) -> {
      if (!ENABLED || !(request instanceof HttpServletRequest httpRequest)) {
        chain.doFilter(request, response);
        return;
      }
      String marker = httpRequest.getHeader(HEADER);
      if (marker == null) {
        chain.doFilter(request, response);
        return;
      }
      String[] parts = marker.split(":", -1);
      if (parts.length != 4 || !matches(parts[0], parts[1], httpRequest)) {
        throw new IllegalArgumentException("Invalid synthetic request attribution");
      }
      Probe probe =
          new Probe(parts[0], parts[1], Long.parseLong(parts[2]), Long.parseLong(parts[3]));
      ACTIVE.set(probe);
      boolean completed = false;
      try {
        chain.doFilter(request, response);
        completed = true;
      } finally {
        ACTIVE.remove();
        int status = ((HttpServletResponse) response).getStatus();
        ROWS.add(probe.row(status, completed));
        if (completed && status == 200) {
          probe.keepReplay();
        }
      }
    };
  }

  private static boolean matches(String route, String source, HttpServletRequest request) {
    boolean mixed = source.equals(SWEEP) || source.equals(WORKER);
    return switch (route) {
      case MEDIUM_CUSTOMER -> mixed && "POST".equals(request.getMethod())
          && "/api/customers/slice".equals(request.getRequestURI());
      case MAIN_PREVIEW, OFFICE_PREVIEW -> source.equals(PREVIEW) && "GET".equals(request.getMethod())
          && request.getRequestURI().startsWith("/api/import-batches/")
          && request.getRequestURI().endsWith("/preview")
          && "0".equals(request.getParameter("page"));
      default -> false;
    };
  }

  static void connection(long nanos) {
    Probe probe = ENABLED ? ACTIVE.get() : null;
    if (probe != null) {
      probe.connectionCalls++;
      probe.connectionNanos += nanos;
    }
  }

  static boolean active() {
    return ENABLED && ACTIVE.get() != null;
  }

  static void statement(String sql, List<SqlRecorder.ParamCall> params, long nanos) {
    Probe probe = ENABLED ? ACTIVE.get() : null;
    if (probe != null) {
      probe.statementCalls++;
      probe.statementNanos += nanos;
      if (nanos > probe.maxStatementNanos) {
        probe.maxStatementNanos = nanos;
        probe.maxStatementOrdinal = probe.statementCalls;
        if (nanos >= JDBC_CALLER_MIN_NANOS && MEDIUM_CUSTOMER.equals(probe.route)) {
          probe.maxStatementCaller =
              CALL_STACK.walk(
                  frames ->
                      frames.filter(
                              frame ->
                                  frame.getClassName().startsWith("com.sairo.be.")
                                      && !frame.getClassName().startsWith("com.sairo.be.perf."))
                          .findFirst()
                          .map(frame -> frame.getClassName() + "." + frame.getMethodName())
                          .orElse(""));
          if (probe.maxStatementCaller.startsWith(CUSTOMER_READ_PREFIX)
              && sql != null
              && SqlRecorder.explainable(sql)) {
            probe.replay = new SqlRecorder.Stat(sql);
            probe.replay.maxNanos = nanos;
            probe.replay.slowestParams = List.copyOf(params);
            probe.replayOrdinal = probe.statementCalls;
          }
        }
      }
    }
  }

  static void write() {
    if (!ENABLED) {
      return;
    }
    PerfReport.write(
        "request-attribution.csv",
        "route,source,id,client_epoch_ms,entry_epoch_ms,status,completed,wall_ms,thread_cpu_ms,"
            + "thread_non_cpu_ms,monitor_blocked_ms,jvm_waited_ms,jdbc_calls,jdbc_total_ms,"
            + "jdbc_max_ms,connection_calls,connection_total_ms,cgroup_throttled_periods,"
            + "cgroup_throttled_ms,jdbc_max_ordinal,jdbc_max_caller,jvm_gc_count,jvm_gc_ms\n"
            + String.join("\n", ROWS)
            + "\n");
    if (!ROWS.stream().anyMatch(row -> row.startsWith(MEDIUM_CUSTOMER + ","))
        || !ROWS.stream().anyMatch(row -> row.startsWith(MAIN_PREVIEW + ","))
        || !ROWS.stream().anyMatch(row -> row.startsWith(OFFICE_PREVIEW + ","))) {
      throw new IllegalStateException("Synthetic request attribution did not capture all groups");
    }
  }

  static void writePlans(DataSource dataSource) {
    if (!ENABLED) {
      return;
    }
    StringBuilder summary =
        new StringBuilder(
            "id,replay_ordinal,observed_jdbc_ms,replay_measured,planning_ms,execution_ms,plan_nodes\n");
    long previewStart = MAIN_PREVIEW_START.get();
    long previewEnd = MAIN_PREVIEW_END.get();
    for (ReplaySample sample :
        REPLAYS.stream()
            .filter(row -> row.epochMillis() >= previewStart && row.epochMillis() < previewEnd)
            .sorted(Comparator.comparingLong(ReplaySample::wallNanos).reversed())
            .limit(2)
            .toList()) {
      SqlRecorder.ExplainSummary plan = SqlRecorder.explainSummary(dataSource, sample.statement());
      summary.append(
          String.format(
              Locale.ROOT,
              "%d,%d,%.3f,%b,%.3f,%.3f,%s\n",
              sample.id(),
              sample.ordinal(),
              sample.statement().maxMillis(),
              plan.measured(),
              plan.planningMillis(),
              plan.executionMillis(),
              plan.nodes()));
    }
    REPLAYS.clear();
    PerfReport.write("request-plan-summary.csv", summary.toString());
  }

  private record ReplaySample(
      long id, long epochMillis, long wallNanos, int ordinal, SqlRecorder.Stat statement) {}

  private record Gc(long count, long millis) {
    static Gc read() {
      long count = 0;
      long millis = 0;
      boolean available = false;
      for (GarbageCollectorMXBean collector : COLLECTORS) {
        long currentCount = collector.getCollectionCount();
        long currentMillis = collector.getCollectionTime();
        if (currentCount >= 0 && currentMillis >= 0) {
          count += currentCount;
          millis += currentMillis;
          available = true;
        }
      }
      return available ? new Gc(count, millis) : new Gc(-1, -1);
    }
  }

  private static Path cpuStatPath() {
    try (var lines = Files.lines(Path.of("/proc/self/cgroup"))) {
      return lines.filter(line -> line.startsWith("0::/"))
          .findFirst()
          .map(line -> Path.of("/sys/fs/cgroup").resolve(line.substring(4)).resolve("cpu.stat"))
          .orElse(null);
    } catch (IOException e) {
      return null;
    }
  }

  private record Quota(long periods, long micros) {
    static Quota read() {
      if (CPU_STAT == null) {
        return new Quota(-1, -1);
      }
      long periods = -1;
      long micros = -1;
      try {
        for (String line : Files.readAllLines(CPU_STAT)) {
          if (line.startsWith("nr_throttled ")) {
            periods = Long.parseLong(line.substring("nr_throttled ".length()));
          } else if (line.startsWith("throttled_usec ")) {
            micros = Long.parseLong(line.substring("throttled_usec ".length()));
          }
        }
      } catch (IOException | NumberFormatException e) {
        return new Quota(-1, -1);
      }
      return new Quota(periods, micros);
    }
  }

  private record ThreadWait(long blockedMillis, long waitedMillis) {
    static ThreadWait read() {
      var info = THREADS.getThreadInfo(Thread.currentThread().threadId());
      return info == null
          ? new ThreadWait(-1, -1)
          : new ThreadWait(info.getBlockedTime(), info.getWaitedTime());
    }
  }

  private static long delta(long start, long end) {
    return start < 0 || end < start ? -1 : end - start;
  }

  private static double milliseconds(long nanos) {
    return nanos < 0 ? -1 : nanos / 1_000_000.0;
  }

  private static final class Probe {
    private final String route;
    private final String source;
    private final long id;
    private final long clientEpochMillis;
    private final long entryEpochMillis = System.currentTimeMillis();
    private final Quota quota = Quota.read();
    private final ThreadWait wait = ThreadWait.read();
    private final Gc gc = Gc.read();
    private final long started = System.nanoTime();
    private final long cpu = THREADS.getCurrentThreadCpuTime();
    private int statementCalls;
    private long statementNanos;
    private long maxStatementNanos;
    private int maxStatementOrdinal;
    private String maxStatementCaller = "";
    private int connectionCalls;
    private long connectionNanos;
    private SqlRecorder.Stat replay;
    private int replayOrdinal;

    Probe(String route, String source, long id, long clientEpochMillis) {
      this.route = route;
      this.source = source;
      this.id = id;
      this.clientEpochMillis = clientEpochMillis;
    }

    void keepReplay() {
      if (MAIN_PREVIEW.equals(route)) {
        MAIN_PREVIEW_START.accumulateAndGet(entryEpochMillis, Math::min);
        MAIN_PREVIEW_END.accumulateAndGet(System.currentTimeMillis(), Math::max);
      } else if (replay != null) {
        REPLAYS.add(
            new ReplaySample(id, entryEpochMillis, System.nanoTime() - started, replayOrdinal, replay));
      }
    }

    String row(int status, boolean completed) {
      long wall = System.nanoTime() - started;
      long used = delta(cpu, THREADS.getCurrentThreadCpuTime());
      ThreadWait finalWait = ThreadWait.read();
      Quota finalQuota = Quota.read();
      Gc finalGc = Gc.read();
      long throttledMicros = delta(quota.micros(), finalQuota.micros());
      return String.format(
          Locale.ROOT,
          "%s,%s,%d,%d,%d,%d,%b,%.3f,%.3f,%.3f,%d,%d,%d,%.3f,%.3f,%d,%.3f,%d,%.3f,%d,%s,%d,%d",
          route,
          source,
          id,
          clientEpochMillis,
          entryEpochMillis,
          status,
          completed,
          milliseconds(wall),
          milliseconds(used),
          milliseconds(used >= 0 ? Math.max(0, wall - used) : -1),
          delta(wait.blockedMillis(), finalWait.blockedMillis()),
          delta(wait.waitedMillis(), finalWait.waitedMillis()),
          statementCalls,
          milliseconds(statementNanos),
          milliseconds(maxStatementNanos),
          connectionCalls,
          milliseconds(connectionNanos),
          delta(quota.periods(), finalQuota.periods()),
          throttledMicros < 0 ? -1 : throttledMicros / 1000.0,
          maxStatementOrdinal,
          maxStatementCaller,
          delta(gc.count(), finalGc.count()),
          delta(gc.millis(), finalGc.millis()));
    }
  }
}
