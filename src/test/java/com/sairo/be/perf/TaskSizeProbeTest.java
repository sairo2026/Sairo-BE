package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.SessionTestSupport;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.SessionRepository;

@PerfTest
@SuppressWarnings({"rawtypes", "unchecked"})
class TaskSizeProbeTest {

  private static final boolean SLICE = !"s".equals(System.getenv("PERF_TASK_VARIANT"));
  private static final boolean SWITCHED_OFF = "o".equals(System.getenv("PERF_TASK_VARIANT"));
  private static final Pattern TASK_ID = Pattern.compile("\"taskId\":(\\d+)");
  private static final Pattern TOTAL = Pattern.compile("\"totalElements\":(\\d+)");
  private static final Pattern CURSOR = Pattern.compile("\"nextCursor\":\"([^\"]+)\"");
  private static final int COLD = 3;
  private static final int WARM = 25;
  private static final int SKIPPED = 5;
  private static final Duration BUDGET = Duration.ofSeconds(20);

  @Autowired JdbcTemplate jdbc;
  @Autowired Environment environment;
  @Autowired SessionRepository sessionRepository;

  private final HttpClient http = HttpClient.newHttpClient();
  private final StringBuilder rows =
      new StringBuilder(
          "tasks,shared,viewer,path,view,status,found,rows_hash,codes,first_ms,warm_n,p50_ms,"
              + "p95_ms,max_ms\n");
  private final StringBuilder writes =
      new StringBuilder("tasks,shared,operation,codes,n,p50_ms,p95_ms,max_ms\n");

  private record Office(long id, int tasks, boolean shared, long first) {}

  private record Call(String path, String view, String status) {}

  private record Answer(int code, double elapsed, String body) {}

  private List<Office> offices() {
    return jdbc.query(
        "SELECT office_id, tasks, shared, first_member_id FROM perf_task_size"
            + " ORDER BY large, tasks, shared",
        (rs, rowNum) -> new Office(rs.getLong(1), rs.getInt(2), rs.getBoolean(3), rs.getLong(4)));
  }

  private Map<String, Cookie> viewers(Office office) {
    Map<String, Cookie> viewers = new LinkedHashMap<>();
    viewers.put("owner", cookie(office, 0, StaffRole.OWNER));
    viewers.put("agent", cookie(office, 1, StaffRole.AGENT));
    viewers.put("rare-agent", cookie(office, 3, StaffRole.AGENT));
    return viewers;
  }

  private Cookie cookie(Office office, int index, StaffRole role) {
    long member = office.first() + index;
    long user =
        jdbc.queryForObject(
            "SELECT user_id FROM office_membership WHERE id = ? AND role = ?",
            Long.class,
            member,
            role.name());
    var sessions = new SessionTestSupport(sessionRepository);
    var principal = new StaffPrincipal(user, member, office.id(), "시험회원", role);
    return sessions.cookie(sessions.createMemberSession(principal, Instant.now(), Instant.now()));
  }

  private static List<Call> calls(Office office, String viewer) {
    List<Call> calls = new ArrayList<>();
    boolean rare = viewer.equals("rare-agent");
    if (rare && !office.shared()) {
      return calls;
    }
    for (String path : SLICE ? List.of("list", "slice") : List.of("list")) {
      for (String view :
          rare ? List.of("SHARED", "") : List.of("ASSIGNED", "PERSONAL", "SHARED", "")) {
        for (String status : List.of("TODO", "")) {
          calls.add(new Call(path, view, status));
        }
      }
    }
    if (viewer.equals("owner")) {
      calls.add(new Call("list-rare-assignee", "", ""));
      calls.add(new Call("list-page-40", "", ""));
    }
    if (viewer.equals("agent") && SLICE) {
      for (String view : List.of("ASSIGNED", "PERSONAL", "SHARED", "")) {
        calls.add(new Call("slice-next", view, ""));
      }
    }
    return calls;
  }

  @Test
  void migrate() {
    PerfReport.line(
        "- 적용된 마이그레이션 최대 버전: "
            + jdbc.queryForObject(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success",
                Integer.class));
  }

  @Test
  void measure() throws Exception {
    List<Office> offices = offices();
    assertThat(offices).hasSize(8);
    jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_buffercache");
    Office small = offices.getFirst();
    Map<String, Cookie> warming = viewers(small);
    for (int i = 0; i < 30; i++) {
      for (var viewer : warming.entrySet()) {
        for (Call call : calls(small, viewer.getKey())) {
          send(small, call, viewer.getValue(), cursor(small, call, viewer.getValue()), 60);
        }
      }
    }
    for (Office office : SWITCHED_OFF ? offices.subList(7, 8) : offices) {
      for (var viewer : viewers(office).entrySet()) {
        for (Call call : calls(office, viewer.getKey())) {
          measure(office, viewer.getKey(), viewer.getValue(), call);
        }
      }
    }
  }

  private void measure(Office office, String viewer, Cookie cookie, Call call) throws Exception {
    String cursor = cursor(office, call, cookie);
    List<String> first = new ArrayList<>();
    List<Integer> codes = new ArrayList<>();
    Answer last = null;
    for (int round = 0; round < COLD; round++) {
      cold();
      open(cookie);
      last = send(office, call, cookie, cursor, 60);
      first.add(String.format("%.1f", last.elapsed()));
      codes.add(last.code());
    }
    List<Double> warm = new ArrayList<>();
    long end = System.nanoTime() + BUDGET.toNanos();
    for (int i = 0; i < WARM && (i < SKIPPED + 3 || System.nanoTime() < end); i++) {
      last = send(office, call, cookie, cursor, 60);
      codes.add(last.code());
      if (i >= SKIPPED) {
        warm.add(last.elapsed());
      }
    }
    Collections.sort(warm);
    String ids =
        TASK_ID
            .matcher(last.body())
            .results()
            .map(m -> m.group(1))
            .collect(Collectors.joining(","));
    Matcher total = TOTAL.matcher(last.body());
    rows.append(
        String.format(
            "%d,%s,%s,%s,%s,%s,%s,%08x,%s,%s,%d,%.1f,%.1f,%.1f%n",
            office.tasks(),
            office.shared(),
            viewer,
            call.path(),
            call.view().isEmpty() ? "NONE" : call.view(),
            call.status().isEmpty() ? "ALL" : call.status(),
            total.find() ? total.group(1) : "-",
            ids.hashCode(),
            codes(codes),
            String.join("/", first),
            warm.size(),
            quantile(warm, 0.5),
            quantile(warm, 0.95),
            warm.getLast()));
    PerfReport.write("task-size-http.csv", rows.toString());
  }

  private static String codes(List<Integer> codes) {
    return codes.stream()
        .collect(Collectors.groupingBy(c -> c, java.util.TreeMap::new, Collectors.counting()))
        .entrySet()
        .stream()
        .map(entry -> entry.getKey() + "x" + entry.getValue())
        .collect(Collectors.joining("/"));
  }

  private static double quantile(List<Double> sorted, double at) {
    return sorted.get((int) Math.ceil(at * sorted.size()) - 1);
  }

  @Test
  void plans() throws Exception {
    Office office = offices().getLast();
    for (var viewer : viewers(office).entrySet()) {
      for (Call call : calls(office, viewer.getKey())) {
        if (call.path().equals("slice-next")) {
          continue;
        }
        cold();
        open(viewer.getValue());
        for (String round : List.of("first", "again")) {
          jdbc.execute(
              "DO $$ BEGIN RAISE LOG 'PLAN-OF %', '"
                  + String.join(
                      " ", viewer.getKey(), call.path(), call.view(), call.status(), round)
                  + "'; END $$");
          Answer answer = send(office, call, viewer.getValue(), null, 400);
          PerfReport.line(
              String.format(
                  "- %s %s %s: %d, %.1fms",
                  viewer.getKey(), call, round, answer.code(), answer.elapsed()));
        }
      }
    }
  }

  @Test
  void writes() throws Exception {
    List<Office> offices = offices();
    for (Office office : List.of(offices.getFirst(), offices.getLast())) {
      Cookie owner = cookie(office, 0, StaffRole.OWNER);
      Map<String, List<Double>> times = new LinkedHashMap<>();
      Map<String, List<Integer>> codes = new LinkedHashMap<>();
      for (int i = 0; i < 220; i++) {
        boolean kept = i >= 20;
        Answer made = write(times, codes, kept, "create", owner, "POST", "/api/tasks", task(i), 0);
        long id = number(TASK_ID, made.body());
        String shares = "/api/work/shares/TASK/" + id;
        long one = office.first() + 1;
        long two = office.first() + 2;
        write(times, codes, kept, "share", owner, "PUT", shares, members(List.of(), one, two), 0);
        write(times, codes, kept, "unshare", owner, "PUT", shares, members(List.of(one, two)), 0);
        write(
            times,
            codes,
            kept,
            "edit-memo",
            owner,
            "PATCH",
            "/api/tasks/" + id,
            "{\"memo\":\"고침\"}",
            version(id));
        long version = version(id);
        write(
            times,
            codes,
            kept,
            "reassign",
            owner,
            "POST",
            "/api/work/reassign",
            "{\"toMembershipId\":"
                + one
                + ",\"items\":[{\"targetType\":\"TASK\",\"targetId\":"
                + id
                + ",\"version\":"
                + version
                + "}]}",
            0);
        write(
            times,
            codes,
            kept,
            "done",
            owner,
            "PATCH",
            "/api/tasks/" + id,
            "{\"status\":\"DONE\"}",
            version(id));
        write(times, codes, kept, "delete", owner, "DELETE", "/api/tasks/" + id, null, 0);
        if (i % 10 == 0) {
          bulk(times, codes, kept, office);
        }
      }
      for (var operation : times.entrySet()) {
        written(office, operation.getKey(), operation.getValue(), codes.get(operation.getKey()));
      }
      List<Callable<List<Answer>>> writers = new ArrayList<>();
      for (int thread = 0; thread < 8; thread++) {
        int from = thread * 1000;
        writers.add(
            () -> {
              List<Answer> made = new ArrayList<>();
              for (int i = 0; i < 40; i++) {
                made.add(request(owner, "POST", "/api/tasks", task(from + i), 0, 60));
              }
              return made;
            });
      }
      var pool = Executors.newFixedThreadPool(writers.size());
      try {
        List<Answer> made = new ArrayList<>();
        for (var future : pool.invokeAll(writers)) {
          made.addAll(future.get());
        }
        written(
            office,
            "create-by-8",
            made.stream().map(Answer::elapsed).collect(Collectors.toList()),
            made.stream().map(Answer::code).toList());
        for (Answer answer : made) {
          long id = number(TASK_ID, answer.body());
          assertThat(request(owner, "DELETE", "/api/tasks/" + id, null, 0, 60).code())
              .isBetween(200, 299);
        }
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private void bulk(
      Map<String, List<Double>> times,
      Map<String, List<Integer>> codes,
      boolean kept,
      Office office) {
    List<String> statements =
        List.of(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date) SELECT "
                + office.id()
                + ", '측정 묶음 업무', "
                + office.first()
                + " + g % 3, current_date FROM generate_series(1, 100) g",
            "DELETE FROM task WHERE office_id = "
                + office.id()
                + " AND title = '측정 묶음 업무' AND id > (SELECT max(id) - 1000 FROM task)");
    for (String statement : statements) {
      long start = System.nanoTime();
      int changed = jdbc.update(statement);
      double elapsed = (System.nanoTime() - start) / 1e6;
      assertThat(changed).isEqualTo(100);
      if (kept) {
        String operation = statement.startsWith("INSERT") ? "insert-100" : "delete-100";
        times.computeIfAbsent(operation, key -> new ArrayList<>()).add(elapsed);
        codes.computeIfAbsent(operation, key -> new ArrayList<>()).add(200);
      }
    }
  }

  private long version(long id) {
    return jdbc.queryForObject("SELECT version FROM task WHERE id = ?", Long.class, id);
  }

  private static String task(int i) {
    return "{\"title\":\"측정 업무 " + i + "\",\"dueDate\":\"" + LocalDate.now() + "\"}";
  }

  private static String members(List<Long> expected, long... wanted) {
    return "{\"expectedMembershipIds\":"
        + expected
        + ",\"membershipIds\":"
        + java.util.Arrays.toString(wanted)
        + "}";
  }

  private static long number(Pattern pattern, String body) {
    Matcher matcher = pattern.matcher(body);
    assertThat(matcher.find()).as(body).isTrue();
    return Long.parseLong(matcher.group(1));
  }

  private Answer write(
      Map<String, List<Double>> times,
      Map<String, List<Integer>> codes,
      boolean kept,
      String operation,
      Cookie cookie,
      String method,
      String path,
      String body,
      long version)
      throws Exception {
    Answer answer = request(cookie, method, path, body, version, 60);
    assertThat(answer.code()).as(operation + " " + answer.body()).isBetween(200, 299);
    if (kept) {
      times.computeIfAbsent(operation, key -> new ArrayList<>()).add(answer.elapsed());
      codes.computeIfAbsent(operation, key -> new ArrayList<>()).add(answer.code());
    }
    return answer;
  }

  private void written(Office office, String operation, List<Double> times, List<Integer> codes) {
    Collections.sort(times);
    writes.append(
        String.format(
            "%d,%s,%s,%s,%d,%.1f,%.1f,%.1f%n",
            office.tasks(),
            office.shared(),
            operation,
            codes(codes),
            times.size(),
            quantile(times, 0.5),
            quantile(times, 0.95),
            times.getLast()));
    PerfReport.write("task-size-writes.csv", writes.toString());
  }

  private String cursor(Office office, Call call, Cookie cookie) throws Exception {
    if (!call.path().equals("slice-next")) {
      return null;
    }
    Answer answer = send(office, new Call("slice", call.view(), call.status()), cookie, null, 60);
    Matcher next = CURSOR.matcher(answer.body());
    return next.find() ? next.group(1) : null;
  }

  private Answer send(Office office, Call call, Cookie cookie, String cursor, int seconds)
      throws Exception {
    if (call.path().startsWith("slice")) {
      String criteria =
          java.util.stream.Stream.of(
                  call.view().isEmpty() ? "" : "\"view\":\"" + call.view() + "\"",
                  call.status().isEmpty() ? "" : "\"status\":\"" + call.status() + "\"")
              .filter(field -> !field.isEmpty())
              .collect(Collectors.joining(","));
      return request(
          cookie,
          "POST",
          "/api/tasks/slice",
          "{\"criteria\":{"
              + criteria
              + "},"
              + (cursor == null ? "" : "\"cursor\":\"" + cursor + "\",")
              + "\"size\":25}",
          0,
          seconds);
    }
    String query =
        "/api/tasks?size=25"
            + (call.view().isEmpty() ? "" : "&view=" + call.view())
            + (call.status().isEmpty() ? "" : "&status=" + call.status())
            + switch (call.path()) {
              case "list-rare-assignee" -> "&assigneeMembershipId=" + (office.first() + 3);
              case "list-page-40" -> "&page=40";
              default -> "";
            };
    return request(cookie, "GET", query, null, 0, seconds);
  }

  private void open(Cookie cookie) throws Exception {
    assertThat(request(cookie, "GET", "/api/property-categories", null, 0, 60).code())
        .isEqualTo(200);
  }

  private Answer request(
      Cookie cookie, String method, String path, String body, long version, int seconds)
      throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:" + environment.getProperty("local.server.port") + path))
            .timeout(Duration.ofSeconds(seconds))
            .header(
                "Cookie",
                cookie.getName()
                    + "="
                    + cookie.getValue()
                    + "; XSRF-TOKEN="
                    + AuthFlowSupport.CSRF_VALUE);
    if (body == null) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request
          .header("Content-Type", "application/json")
          .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
          .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    }
    if (version > 0) {
      request.header("If-Match", String.valueOf(version));
    }
    long start = System.nanoTime();
    var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    return new Answer(response.statusCode(), (System.nanoTime() - start) / 1e6, response.body());
  }

  private void cold() throws Exception {
    jdbc.execute("CHECKPOINT");
    jdbc.queryForObject(
        "SELECT count(*) FILTER (WHERE pg_buffercache_evict(b.bufferid)) FROM pg_buffercache b"
            + " JOIN pg_class c ON b.relfilenode = pg_relation_filenode(c.oid)"
            + " WHERE b.reldatabase = (SELECT oid FROM pg_database"
            + " WHERE datname = current_database()) AND c.relnamespace = 'public'::regnamespace",
        Long.class);
    int code =
        new ProcessBuilder("sudo", "sh", "-c", "sync; echo 3 > /proc/sys/vm/drop_caches")
            .inheritIO()
            .start()
            .waitFor();
    assertThat(code).isZero();
    Thread.sleep(200);
  }
}
