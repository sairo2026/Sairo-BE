package com.sairo.be.perf;

import com.sun.management.OperatingSystemMXBean;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import org.springframework.web.filter.OncePerRequestFilter;

final class RequestProbe {

  static final boolean ENABLED =
      Boolean.parseBoolean(System.getenv().getOrDefault("PERF_REQUEST_PROBE", "false"));
  private static final Path THREAD = Path.of("/proc/thread-self/schedstat");
  private static final ThreadLocal<Trace> CURRENT = new ThreadLocal<>();
  private static final Map<Integer, Path> BACKENDS = new ConcurrentHashMap<>();
  private static final Map<String, String> KINDS = new ConcurrentHashMap<>();
  private static final Map<String, String> STATEMENTS = new ConcurrentHashMap<>();
  private static final ConcurrentLinkedQueue<String> ROWS = new ConcurrentLinkedQueue<>();
  private static final ConcurrentLinkedQueue<String> JVM = new ConcurrentLinkedQueue<>();
  private static final ConcurrentLinkedQueue<String> THREADS = new ConcurrentLinkedQueue<>();
  private static final Map<String, Long> THREAD_CPU = new ConcurrentHashMap<>();
  private static volatile long began;

  private RequestProbe() {}

  private static final class Trace {
    long acquire;
    final List<String> statements = new ArrayList<>();
    long wall;
    long run;
    long wait;
  }

  static void begin(long startedAt, HikariPoolMXBean pool) {
    ROWS.clear();
    if (!ENABLED) {
      return;
    }
    began = startedAt;
    var compilation = ManagementFactory.getCompilationMXBean();
    var process = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    Thread.ofPlatform()
        .daemon()
        .name("perf-cpu-probe")
        .start(
            () -> {
              while (System.nanoTime() - startedAt < 40_000_000_000L) {
                sampleThreads(startedAt);
                LockSupport.parkNanos(500_000_000L);
              }
            });
    Thread.ofPlatform()
        .daemon()
        .name("perf-jvm-probe")
        .start(
            () -> {
              while (System.nanoTime() - startedAt < 40_000_000_000L) {
                JVM.add(
                    String.format(
                        Locale.ROOT,
                        "%.1f,%d,%d,%d,%d,%d",
                        (System.nanoTime() - startedAt) / 1e6,
                        compilation.getTotalCompilationTime(),
                        process.getProcessCpuTime() / 1_000_000,
                        ManagementFactory.getGarbageCollectorMXBeans().stream()
                            .mapToLong(gc -> Math.max(0, gc.getCollectionTime()))
                            .sum(),
                        pool.getActiveConnections(),
                        pool.getThreadsAwaitingConnection()));
                LockSupport.parkNanos(100_000_000L);
              }
            });
  }

  private static void sampleThreads(long startedAt) {
    try (DirectoryStream<Path> tasks = Files.newDirectoryStream(Path.of("/proc/self/task"))) {
      for (Path task : tasks) {
        try {
          String name = Files.readString(task.resolve("comm")).strip().replaceAll("[#0-9,-]+", "");
          long run = Long.parseLong(Files.readString(task.resolve("schedstat")).split(" ")[0]);
          THREAD_CPU.merge(name + "," + task.getFileName(), run, Math::max);
        } catch (IOException ignored) {
          continue;
        }
      }
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    Map<String, Long> groups = new java.util.TreeMap<>();
    THREAD_CPU.forEach((key, run) -> groups.merge(key.split(",")[0], run, Long::sum));
    String at = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - startedAt) / 1e6);
    groups.forEach((name, run) -> THREADS.add(at + "," + name + "," + run / 1_000_000));
  }

  static void kind(Cookie cookie, String kind) {
    if (ENABLED) {
      KINDS.put(cookie.getValue(), kind);
    }
  }

  static void acquired(long nanos) {
    Trace trace = CURRENT.get();
    if (trace != null) {
      trace.acquire += nanos;
    }
  }

  static long[] statementStarted(Connection connection) {
    if (CURRENT.get() == null) {
      return null;
    }
    return backend(connection);
  }

  static void statementFinished(Connection connection, long[] before, String sql, long nanos) {
    Trace trace = CURRENT.get();
    if (trace == null || before == null) {
      return;
    }
    long[] after = backend(connection);
    long run = after[0] - before[0];
    long wait = after[1] - before[1];
    trace.wall += nanos;
    trace.run += run;
    trace.wait += wait;
    String key = Integer.toHexString(sql.hashCode());
    STATEMENTS.putIfAbsent(key, sql.replaceAll("\\s+", " ").replace('"', '\''));
    trace.statements.add(
        String.format(Locale.ROOT, "%s:%.1f/%.1f/%.1f", key, nanos / 1e6, run / 1e6, wait / 1e6));
  }

  static void write() {
    if (!ENABLED) {
      return;
    }
    PerfReport.write(
        "request-probe.csv",
        "start_ms,method,path,kind,status,wall_ms,java_run_ms,java_wait_ms,acquire_ms,"
            + "sql_wall_ms,pg_run_ms,pg_wait_ms,statements\n"
            + String.join("\n", ROWS)
            + "\n");
    PerfReport.write(
        "request-probe-jvm.csv",
        "at_ms,jit_ms,process_cpu_ms,gc_ms,active,pending\n" + String.join("\n", JVM) + "\n");
    PerfReport.write(
        "request-probe-threads.csv", "at_ms,threads,cpu_ms\n" + String.join("\n", THREADS) + "\n");
    StringBuilder statements = new StringBuilder("key,sql\n");
    STATEMENTS.forEach(
        (key, sql) -> statements.append(key).append(",\"").append(sql).append("\"\n"));
    PerfReport.write("request-probe-sql.csv", statements.toString());
  }

  private static long[] backend(Connection connection) {
    try {
      Class<?> driver = Class.forName("org.postgresql.PGConnection");
      int pid = (int) driver.getMethod("getBackendPID").invoke(connection.unwrap(driver));
      Path path = BACKENDS.computeIfAbsent(pid, RequestProbe::hostSchedstat);
      return schedstat(path);
    } catch (java.sql.SQLException | ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Path hostSchedstat(int pid) {
    try (DirectoryStream<Path> processes = Files.newDirectoryStream(Path.of("/proc"), "[0-9]*")) {
      for (Path process : processes) {
        try {
          String status = Files.readString(process.resolve("status"));
          if (status.startsWith("Name:\tpostgres\n")
              && status.contains("\nNSpid:\t")
              && status
                  .substring(status.indexOf("\nNSpid:\t") + 1)
                  .lines()
                  .findFirst()
                  .orElse("")
                  .endsWith("\t" + pid)) {
            return process.resolve("schedstat");
          }
        } catch (IOException ignored) {
          continue;
        }
      }
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    return Path.of("/proc/missing/schedstat");
  }

  private static long[] schedstat(Path path) {
    try {
      String[] values = Files.readString(path).strip().split(" ");
      return new long[] {Long.parseLong(values[0]), Long.parseLong(values[1])};
    } catch (IOException e) {
      return new long[] {0, 0};
    }
  }

  static final class Filter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      if (began == 0 || !request.getRequestURI().startsWith("/api/")) {
        chain.doFilter(request, response);
        return;
      }
      Trace trace = new Trace();
      CURRENT.set(trace);
      long[] before = schedstat(THREAD);
      long started = System.nanoTime();
      try {
        chain.doFilter(request, response);
      } finally {
        long wall = System.nanoTime() - started;
        long[] after = schedstat(THREAD);
        CURRENT.remove();
        ROWS.add(
            String.format(
                Locale.ROOT,
                "%.1f,%s,%s,%s,%d,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f,%s",
                (started - began) / 1e6,
                request.getMethod(),
                request.getRequestURI().replaceAll("[0-9]+", "N"),
                kindOf(request),
                response.getStatus(),
                wall / 1e6,
                (after[0] - before[0]) / 1e6,
                (after[1] - before[1]) / 1e6,
                trace.acquire / 1e6,
                trace.wall / 1e6,
                trace.run / 1e6,
                trace.wait / 1e6,
                String.join("|", trace.statements)));
      }
    }

    private static String kindOf(HttpServletRequest request) {
      if (request.getCookies() != null) {
        for (Cookie cookie : request.getCookies()) {
          String kind = KINDS.get(cookie.getValue());
          if (kind != null) {
            return kind;
          }
        }
      }
      return "";
    }
  }
}
