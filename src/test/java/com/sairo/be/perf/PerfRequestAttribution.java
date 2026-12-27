package com.sairo.be.perf;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Synthetic request timings only. Never records SQL, bind parameters or request fields. */
final class PerfRequestAttribution {
  static final String HEADER = "X-Sairo-Perf-Attribution";
  static final String CUSTOMER = "medium-customer-keyword-few";
  static final String MAIN_PREVIEW = "main-preview-page-zero";
  static final String OFFICE_PREVIEW = "office-preview-page-zero";

  private static final boolean ENABLED = "true".equals(System.getenv("PERF_REQUEST_ATTRIBUTION"));
  private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
  private static final Path CPU_STAT = ENABLED ? cpuStatPath() : null;
  private static final Queue<String> ROWS = new ConcurrentLinkedQueue<>();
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

  static void mark(MockHttpServletRequestBuilder request, String route) {
    if (ENABLED) {
      request.header(HEADER, route + ":" + IDs.incrementAndGet() + ":" + System.currentTimeMillis());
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
      if (parts.length != 3 || !matches(parts[0], httpRequest)) {
        throw new IllegalArgumentException("Invalid synthetic request attribution");
      }
      Probe probe = new Probe(parts[0], Long.parseLong(parts[1]), Long.parseLong(parts[2]));
      ACTIVE.set(probe);
      boolean completed = false;
      try {
        chain.doFilter(request, response);
        completed = true;
      } finally {
        ACTIVE.remove();
        ROWS.add(probe.row(((HttpServletResponse) response).getStatus(), completed));
      }
    };
  }

  private static boolean matches(String route, HttpServletRequest request) {
    return switch (route) {
      case CUSTOMER -> "POST".equals(request.getMethod())
          && "/api/customers/slice".equals(request.getRequestURI());
      case MAIN_PREVIEW, OFFICE_PREVIEW -> "GET".equals(request.getMethod())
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

  static void statement(long nanos) {
    Probe probe = ENABLED ? ACTIVE.get() : null;
    if (probe != null) {
      probe.statementCalls++;
      probe.statementNanos += nanos;
      probe.maxStatementNanos = Math.max(probe.maxStatementNanos, nanos);
    }
  }

  static void write() {
    if (!ENABLED) {
      return;
    }
    PerfReport.write(
        "request-attribution.csv",
        "route,id,client_epoch_ms,entry_epoch_ms,status,completed,wall_ms,thread_cpu_ms,"
            + "thread_non_cpu_ms,monitor_blocked_ms,jvm_waited_ms,jdbc_calls,jdbc_total_ms,"
            + "jdbc_max_ms,connection_calls,connection_total_ms,cgroup_throttled_periods,"
            + "cgroup_throttled_ms\n"
            + String.join("\n", ROWS)
            + "\n");
    if (!ROWS.stream().anyMatch(row -> row.startsWith(CUSTOMER + ","))
        || !ROWS.stream().anyMatch(row -> row.startsWith(MAIN_PREVIEW + ","))
        || !ROWS.stream().anyMatch(row -> row.startsWith(OFFICE_PREVIEW + ","))) {
      throw new IllegalStateException("Synthetic request attribution did not capture all groups");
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
    private final long id;
    private final long clientEpochMillis;
    private final long entryEpochMillis = System.currentTimeMillis();
    private final Quota quota = Quota.read();
    private final ThreadWait wait = ThreadWait.read();
    private final long started = System.nanoTime();
    private final long cpu = THREADS.getCurrentThreadCpuTime();
    private int statementCalls;
    private long statementNanos;
    private long maxStatementNanos;
    private int connectionCalls;
    private long connectionNanos;

    Probe(String route, long id, long clientEpochMillis) {
      this.route = route;
      this.id = id;
      this.clientEpochMillis = clientEpochMillis;
    }

    String row(int status, boolean completed) {
      long wall = System.nanoTime() - started;
      long used = delta(cpu, THREADS.getCurrentThreadCpuTime());
      ThreadWait finalWait = ThreadWait.read();
      Quota finalQuota = Quota.read();
      long throttledMicros = delta(quota.micros(), finalQuota.micros());
      return String.format(
          Locale.ROOT,
          "%s,%d,%d,%d,%d,%b,%.3f,%.3f,%.3f,%d,%d,%d,%.3f,%.3f,%d,%.3f,%d,%.3f",
          route,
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
          throttledMicros < 0 ? -1 : throttledMicros / 1000.0);
    }
  }
}
