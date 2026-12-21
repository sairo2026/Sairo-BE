package com.sairo.be.perf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.ObjectMapper;

final class MixedBrowserTrial {

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private final Path directory;
  private final String frontendSha;
  private long propertyExactCount;
  private long propertyExactRows;
  private long propertyLiveRows;
  private final String productSha;
  private final String executionSha;
  private final ObjectMapper json = new ObjectMapper();

  MixedBrowserTrial(String directory) throws IOException {
    Path runnerTemp = Path.of(System.getenv("RUNNER_TEMP")).toRealPath();
    this.directory = Path.of(directory).toRealPath();
    if (runnerTemp.equals(this.directory) || !this.directory.startsWith(runnerTemp)) {
      throw new IllegalArgumentException("혼합 브라우저 시험은 러너의 새 임시 폴더가 필요합니다.");
    }
    frontendSha = sha("PERF_G10_FRONTEND_SHA");
    productSha = sha("PERF_G10_PRODUCT_SHA");
    executionSha = sha("PERF_G10_EXECUTION_SHA");
  }

  void prepare(JdbcTemplate jdbc, Map<String, Object> actor, int backendPort, int rowsEach)
      throws Exception {
    String database = jdbc.queryForObject("SELECT current_database()", String.class);
    if (database == null || !database.matches("sairo_trial_[1-9][0-9]*")) {
      throw new IllegalStateException("혼합 브라우저 계정은 격리 시드 DB에서만 발급합니다.");
    }
    long officeId = ((Number) actor.get("office_id")).longValue();
    long userId = ((Number) actor.get("user_id")).longValue();
    long membershipId = ((Number) actor.get("id")).longValue();
    String suffix =
        UUID.randomUUID()
            .toString()
            .substring(0, 8)
            .chars()
            .map(c -> c >= '0' && c <= '9' ? 'g' + (c - '0') : c)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
    String email = "g10-" + suffix + "@boundary.invalid";
    String password = UUID.randomUUID() + "aA1-";
    String customer = "혼합 확인 고객 " + suffix;
    String property = "혼합 확인 매물 " + suffix;
    String todayTask = "G10 오늘 업무 " + suffix;
    String nextTask = "G10 내일 업무 " + suffix;
    LocalDate today = LocalDate.now(SEOUL);
    requireOne(
        jdbc.update(
            """
            UPDATE app_user u SET email=?, password_hash=?, email_verified_at=now()
            WHERE u.id=? AND EXISTS (
                SELECT 1 FROM office_membership m JOIN perf_seed_office s ON s.office_id=m.office_id
                WHERE m.user_id=u.id AND m.id=? AND m.office_id=? AND s.kind='LARGE')
            """,
            email,
            new BCryptPasswordEncoder().encode(password),
            userId,
            membershipId,
            officeId));
    jdbc.update(
        """
        INSERT INTO subscription (office_id, plan, status) VALUES (?, 'TEAM', 'ACTIVE')
        ON CONFLICT (office_id) DO UPDATE SET status='ACTIVE', past_due_since=NULL, ended_at=NULL
        """,
        officeId);
    requireOne(
        jdbc.update(
            """
            UPDATE customer SET name=?, updated_at=now() + interval '1 hour'
            WHERE id=(
              SELECT c.id FROM customer c WHERE c.office_id=? AND c.deleted_at IS NULL
                AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id=c.id)
              ORDER BY c.id LIMIT 1)
            """,
            customer,
            officeId));
    requireOne(
        jdbc.update(
            """
            UPDATE property SET name=?, updated_at=now() + interval '1 hour'
            WHERE id=(
              SELECT p.id FROM property p WHERE p.office_id=? AND p.deleted_at IS NULL
                AND p.registration_stage='ACTIVE' ORDER BY p.id LIMIT 1)
            """,
            property,
            officeId));
    for (int day = 0; day < 2; day++) {
      requireOne(
          jdbc.update(
              "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?,?,?,?)",
              officeId,
              day == 0 ? todayTask : nextTask,
              membershipId,
              today.plusDays(day)));
    }
    var visitStart = today.atTime(11, 0).atZone(SEOUL).toOffsetDateTime();
    int visits =
        jdbc.update(
            """
            WITH selected AS (
              SELECT DISTINCT ON (c.id) item.id FROM visit_coordination c
              JOIN visit_schedule_item item ON item.coordination_id=c.id AND item.office_id=c.office_id
              WHERE c.office_id=? AND c.status='CONFIRMED' AND item.result='SCHEDULED'
              ORDER BY c.id, item.id LIMIT 25
            ), ranked AS (SELECT id, row_number() OVER (ORDER BY id) AS position FROM selected)
            UPDATE visit_schedule_item s
              SET scheduled_start_at=CAST(? AS timestamptz) + interval '10 minutes' * (r.position - 1),
                  scheduled_end_at=CAST(? AS timestamptz) + interval '10 minutes' * r.position
              FROM ranked r WHERE s.id=r.id
            """,
            officeId,
            visitStart,
            visitStart);
    if (visits < 20) {
      throw new IllegalStateException("혼합 브라우저용 당일 확정 방문 20건이 부족합니다.");
    }
    int frontendPort = Integer.parseInt(System.getenv("PERF_G10_FRONTEND_PORT"));
    if (backendPort <= 1024 || frontendPort <= 1024 || backendPort == frontendPort) {
      throw new IllegalArgumentException("서로 다른 격리 HTTP 포트가 필요합니다.");
    }
    var propertyCounts =
        jdbc.queryForMap(
            """
            SELECT coalesce((SELECT active_count FROM property_active_count WHERE office_id=?), -1)
                     AS counter,
                   (SELECT count(*) FROM property_exact_search_row WHERE office_id=?) AS exact_rows,
                   (SELECT count(*) FROM property WHERE office_id=? AND deleted_at IS NULL) AS live
            """,
            officeId,
            officeId,
            officeId);
    propertyExactCount = ((Number) propertyCounts.get("counter")).longValue();
    propertyExactRows = ((Number) propertyCounts.get("exact_rows")).longValue();
    propertyLiveRows = ((Number) propertyCounts.get("live")).longValue();
    if (propertyExactCount != propertyExactRows) {
      throw new IllegalStateException("매물 활성 건수 카운터가 정확 검색 행 수와 다릅니다.");
    }
    record(
        "contract.json",
        Map.ofEntries(
            Map.entry("frontendSha", frontendSha),
            Map.entry("backendProductSha", productSha),
            Map.entry("backendExecutionSha", executionSha),
            Map.entry("frontendOrigin", "http://127.0.0.1:" + frontendPort),
            Map.entry("backendOrigin", "http://127.0.0.1:" + backendPort),
            Map.entry("officeId", officeId),
            Map.entry("role", actor.get("role").toString()),
            Map.entry("rowsEach", rowsEach),
            Map.entry("propertyExactCount", propertyExactCount),
            Map.entry("email", email),
            Map.entry("password", password),
            Map.entry("customerListMarker", customer),
            Map.entry("propertyListMarker", property),
            Map.entry("customerSearchTerm", customer),
            Map.entry("propertySearchTerm", property),
            Map.entry("todayTaskTitle", todayTask),
            Map.entry("otherTaskTitle", nextTask),
            Map.entry("device", System.getenv("PERF_G10_DEVICE"))));
    var ready = directory.resolve("ready.json");
    long deadline = System.nanoTime() + Duration.ofMinutes(12).toNanos();
    while (!Files.exists(ready) && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(250);
    }
    if (!Files.isRegularFile(ready)) {
      throw new IllegalStateException("격리 FE의 실제 합성 로그인 준비 표식이 없습니다.");
    }
    var state = json.readTree(ready.toFile());
    if (!frontendSha.equals(state.path("frontendSha").asText())
        || !executionSha.equals(state.path("backendExecutionSha").asText())
        || state.path("browserPrincipalCount").asInt() != 1) {
      throw new IllegalStateException("브라우저 준비 기록의 SHA 또는 계정 수가 다릅니다.");
    }
  }

  void started(int activeUsers) throws IOException {
    record(
        "start.json",
        Map.of(
            "backendExecutionSha",
            executionSha,
            "startedAtEpochMs",
            System.currentTimeMillis(),
            "activeHttpUsers",
            activeUsers,
            "propertyExactCount",
            propertyExactCount,
            "propertyExactRows",
            propertyExactRows,
            "propertyLiveRows",
            propertyLiveRows));
  }

  void stopped() throws IOException {
    record(
        "load-stopped.json",
        Map.of(
            "backendExecutionSha", executionSha, "stoppedAtEpochMs", System.currentTimeMillis()));
  }

  private void record(String filename, Object value) throws IOException {
    Path temporary =
        Files.createTempFile(
            directory,
            "g10-",
            ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      json.writeValue(temporary.toFile(), value);
      Files.move(temporary, directory.resolve(filename), StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static void requireOne(int updated) {
    if (updated != 1) {
      throw new IllegalStateException("혼합 브라우저 합성 시드 한 행을 확인하지 못했습니다.");
    }
  }

  private static String sha(String variable) {
    String value = System.getenv(variable);
    if (value == null || !value.matches("[0-9a-f]{40}")) {
      throw new IllegalArgumentException("혼합 브라우저 시험 SHA가 고정되지 않았습니다.");
    }
    return value;
  }
}
