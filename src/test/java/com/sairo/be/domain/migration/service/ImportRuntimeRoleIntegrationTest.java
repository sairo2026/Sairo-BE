package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestPropertySource(properties = "sairo.export.schedule-enabled=true")
class ImportRuntimeRoleIntegrationTest extends ImportIntegrationTestBase {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final Path DEPLOYED = Path.of("deploy/db-runtime");
  private static final Path PENDING = Path.of("src/test/resources/db/runtime-pending");
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  private static final class Crash extends Error {
    private Crash() {
      super("합성 중단", null, false, false);
    }
  }

  @FunctionalInterface
  private interface Work {
    void run() throws Exception;
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private Clock clock;
  @MockitoSpyBean private ImportRunTransactions transactions;
  @MockitoSpyBean private BulkJobProcessor processor;
  @Autowired private StaffWorkPoller poller;
  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private BulkJobPurger purger;
  @Autowired private ExportGenerationService exports;
  @Autowired private ExportScheduleRunner scheduleRunner;

  private void admin(String sql) throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      statement.execute(sql);
    }
  }

  @BeforeEach
  void applyRuntimeRoles() throws Exception {
    for (String role : List.of(MEMBER, OPERATOR)) {
      admin(
          "DO $$ BEGIN IF to_regrole('"
              + role
              + "') IS NULL THEN CREATE ROLE "
              + role
              + " LOGIN NOINHERIT; END IF; END $$");
    }
    admin("REVOKE CREATE, TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
    for (Path script : scripts()) {
      admin(Files.readString(script));
    }
  }

  @AfterEach
  void removeRuntimeRoles() throws SQLException {
    admin("DROP OWNED BY " + MEMBER + ", " + OPERATOR);
    admin("DROP ROLE " + MEMBER + ", " + OPERATOR);
    admin("GRANT TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " TO PUBLIC");
  }

  private static List<Path> scripts() throws IOException {
    try (var deployed = Files.list(DEPLOYED);
        var pending = Files.list(PENDING)) {
      return Stream.concat(deployed, pending)
          .filter(path -> version(path) > 0)
          .sorted(Comparator.comparingInt(ImportRuntimeRoleIntegrationTest::version))
          .toList();
    }
  }

  private boolean verified(Path script) throws Exception {
    try (Connection connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      String[] steps = Files.readString(script).split(";\\s*\\n", 2);
      statement.execute(steps[0]);
      try (var result = statement.executeQuery(steps[1])) {
        return result.next() && result.getBoolean(1);
      }
    }
  }

  @Test
  void 배포에_옮길_검증_SQL은_권한과_열과_색인이_맞을_때만_통과한다() throws Exception {
    for (String name : List.of("136", "137", "138", "139", "140-index", "140", "158", "162")) {
      assertThat(verified(PENDING.resolve("verify-v" + name + ".sql"))).as(name).isTrue();
    }
    admin("GRANT UPDATE (status) ON public.bulk_job TO " + OPERATOR);
    assertThat(verified(PENDING.resolve("verify-v136.sql"))).isFalse();
    admin("REVOKE INSERT ON public.import_session FROM " + MEMBER);
    assertThat(verified(PENDING.resolve("verify-v139.sql"))).isFalse();
  }

  @Test
  void 확인하지_않은_검사_조건이_남아_있으면_검증_SQL이_통과하지_않는다() throws Exception {
    String name = "notification_notification_type_check";
    String definition =
        jdbcTemplate.queryForObject(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?"
                + " AND conrelid = 'public.notification'::regclass",
            String.class,
            name);
    assertThat(definition).contains("EXPORT_SCHEDULE").doesNotContain("NOT VALID");
    admin(
        "ALTER TABLE public.notification DROP CONSTRAINT "
            + name
            + ", ADD CONSTRAINT "
            + name
            + " "
            + definition
            + " NOT VALID");
    try {
      assertThat(verified(PENDING.resolve("verify-v162.sql"))).isFalse();
    } finally {
      admin("ALTER TABLE public.notification VALIDATE CONSTRAINT " + name);
    }
    assertThat(verified(PENDING.resolve("verify-v162.sql"))).isTrue();
  }

  @Test
  void 내보내기_표의_검사_조건도_기존_행까지_확인해야_검증을_통과한다() throws Exception {
    for (String name : List.of("export_job_status_check", "ck_export_job_period")) {
      String definition =
          jdbcTemplate.queryForObject(
              "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?"
                  + " AND conrelid = 'public.export_job'::regclass",
              String.class,
              name);
      assertThat(definition).startsWith("CHECK").doesNotContain("NOT VALID");
      String table = "ALTER TABLE public.export_job ";
      admin(
          table
              + "DROP CONSTRAINT "
              + name
              + ", ADD CONSTRAINT "
              + name
              + " "
              + definition
              + " NOT VALID");
      try {
        assertThat(verified(PENDING.resolve("verify-v162.sql"))).as(name).isFalse();
      } finally {
        admin(table + "VALIDATE CONSTRAINT " + name);
      }
      assertThat(verified(PENDING.resolve("verify-v162.sql"))).as(name).isTrue();
    }
  }

  @Test
  void 검사_조건을_더하는_이전과_확인하는_이전은_나뉘어_있다() throws IOException {
    Pattern validated = Pattern.compile("VALIDATE CONSTRAINT (\\w+)");
    try (var migrations = Files.list(Path.of("src/main/resources/db/migration"))) {
      for (Path migration : migrations.toList()) {
        String name = migration.getFileName().toString();
        if (Integer.parseInt(name.substring(1, name.indexOf("__"))) < 136) {
          continue;
        }
        String sql = Files.readString(migration);
        Matcher matcher = validated.matcher(sql);
        while (matcher.find()) {
          assertThat(sql).as(name).doesNotContain("ADD CONSTRAINT " + matcher.group(1));
        }
      }
    }
  }

  @Test
  void 이미_쓰던_표에_더하는_검사_조건은_기존_행을_읽지_않고_붙인다() throws IOException {
    List<Integer> owned = List.of(136, 137, 138, 139, 140, 158, 162);
    Pattern created = Pattern.compile("CREATE TABLE public\\.(\\w+)");
    Pattern altered = Pattern.compile("^\\s*ALTER TABLE public\\.(\\w+)");
    Pattern added = Pattern.compile("ADD CONSTRAINT \\w+\\s+CHECK");
    List<String> statements = new ArrayList<>();
    Set<String> fresh = new HashSet<>();
    try (var migrations = Files.list(Path.of("src/main/resources/db/migration"))) {
      for (Path migration : migrations.toList()) {
        String name = migration.getFileName().toString();
        if (!owned.contains(Integer.parseInt(name.substring(1, name.indexOf("__"))))) {
          continue;
        }
        String sql = Files.readString(migration);
        created.matcher(sql).results().forEach(match -> fresh.add(match.group(1)));
        statements.addAll(List.of(sql.split(";")));
      }
    }
    int checked = 0;
    for (String statement : statements) {
      Matcher table = altered.matcher(statement);
      if (!table.find() || fresh.contains(table.group(1))) {
        continue;
      }
      long checks = added.matcher(statement).results().count();
      checked += (int) checks;
      assertThat(statement.split("NOT VALID", -1).length - 1L).as(statement).isEqualTo(checks);
    }
    assertThat(checked).isEqualTo(3);
  }

  @Test
  void 배포_묶음이_다루는_버전의_권한_SQL은_시험_자료에_남겨_두지_않는다() throws IOException {
    Matcher covered =
        Pattern.compile("(?m)^COVERED_THROUGH=(\\d+)$")
            .matcher(Files.readString(DEPLOYED.resolve("split-apply.sh")).replace("\r", ""));
    assertThat(covered.find()).isTrue();
    try (var pending = Files.list(PENDING)) {
      assertThat(pending.map(ImportRuntimeRoleIntegrationTest::version).filter(v -> v > 0))
          .isNotEmpty()
          .allMatch(version -> version > Integer.parseInt(covered.group(1)));
    }
  }

  @Test
  void 배포에_옮길_색인_SQL은_없는_색인을_모두_다시_만든다() throws Exception {
    rebuild("build-v140.sql", 7, "verify-v140-index.sql");
    rebuild("build-v162.sql", 2, "verify-v162.sql");
  }

  private void rebuild(String script, int expected, String verification) throws Exception {
    Pattern create =
        Pattern.compile("^CREATE (?:UNIQUE )?INDEX CONCURRENTLY IF NOT EXISTS (\\w+) .*");
    List<Matcher> builds =
        Files.readString(PENDING.resolve(script))
            .lines()
            .map(create::matcher)
            .filter(Matcher::matches)
            .toList();
    assertThat(builds).hasSize(expected);
    for (Matcher build : builds) {
      admin("DROP INDEX public." + build.group(1));
    }
    assertThat(verified(PENDING.resolve(verification))).isFalse();
    for (Matcher build : builds) {
      admin(build.group());
    }
    assertThat(verified(PENDING.resolve(verification))).isTrue();
  }

  @Test
  void 회원_서버_권한으로_죽은_실행을_모두_이어받아_끝낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie member = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    as(
        MEMBER,
        () -> {
          long drafts = readyPropertyBatch(member, "P-1,합성하나,,,,,,", "P-2,합성둘,,,,,,");
          executeBatch(member, drafts);
          jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
          BulkJobProcessor items = AopTestUtils.getUltimateTargetObject(processor);
          doThrow(new Crash())
              .doCallRealMethod()
              .when(items)
              .processItem(any(), any(), anyInt(), argThat(i -> i != null && i.itemNo() == 2));
          long job =
              id(
                  jsonPostAs(
                      "/api/bulk-jobs",
                      "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":"
                          + "{\"type\":\"IMPORT_BATCH\",\"batchId\":"
                          + drafts
                          + "}}",
                      member),
                  "jobId");
          long session = id(jsonPostAs("/api/import-sessions", "{}", member), "sessionId");
          long file = addToSession(member, session, customerCsv("C-1,가람,,,", "C-2,나래,,,"));
          ImportRunTransactions rows = AopTestUtils.getUltimateTargetObject(transactions);
          doThrow(new Crash())
              .doCallRealMethod()
              .when(rows)
              .writeRow(any(), any(), any(), any(), eq(3), anyBoolean(), any(), any());
          mockMvc
              .perform(jsonPostAs("/api/import-sessions/" + session + "/execute", "", member))
              .andExpect(status().isOk());
          assertThat(batchStatus(file)).isEqualTo("EXECUTING");
          assertThat(count("customer")).isEqualTo(1);
          long upload = startUpload(member, customerCsv("C-3,다온,,,"));
          passTenMinutes(job, file, upload);

          poller.poll();

          assertThat(
                  jdbcTemplate.queryForObject(
                      "SELECT status || ' ' || succeeded_count FROM bulk_job WHERE id = ?",
                      String.class,
                      job))
              .isEqualTo("COMPLETED 2");
          assertThat(batchStatus(file)).isEqualTo("COMPLETED");
          assertThat(count("customer")).isEqualTo(2);
          assertThat(
                  jdbcTemplate.queryForObject(
                      "SELECT status FROM import_session WHERE id = ?", String.class, session))
              .isEqualTo("IDLE");
          mockMvc
              .perform(authedGet("/api/import-uploads/" + upload, member))
              .andExpect(jsonPath("$.status").value("COMPLETED"));
          assertThat(
                  jdbcTemplate.queryForList(
                      "SELECT name FROM shedlock WHERE name LIKE 'staff-work-%' ORDER BY name",
                      String.class))
              .contains("staff-work-bulk-job", "staff-work-import-run", "staff-work-import-upload");
        });
  }

  private void passTenMinutes(long job, long batch, long upload) {
    jdbcTemplate.update(
        "UPDATE bulk_job SET updated_at = now() - interval '10 minutes' WHERE id = ?", job);
    jdbcTemplate.update(
        "UPDATE import_batch SET updated_at = updated_at - interval '10 minutes',"
            + " run_generation = run_generation - interval '10 minutes',"
            + " run_heartbeat_at = run_heartbeat_at - interval '10 minutes' WHERE id = ?",
        batch);
    jdbcTemplate.update(
        "UPDATE import_row_result SET updated_at = updated_at - interval '10 minutes'"
            + " WHERE batch_id = ?",
        batch);
    jdbcTemplate.update(
        "UPDATE import_upload SET status = 'SPLITTING', run_token = 1, run_attempts = 1,"
            + " heartbeat_at = now() - interval '10 minutes' WHERE id = ?",
        upload);
    jdbcTemplate.update(
        "UPDATE shedlock SET lock_until = now() - interval '1 second'"
            + " WHERE name LIKE 'staff-work-%'");
  }

  private long addToSession(Cookie cookie, long session, byte[] content) throws Exception {
    long file =
        id(
            signed(
                multipart("/api/import-batches")
                    .file(new MockMultipartFile("file", "고객.csv", "text/csv", content))
                    .param("targetType", "CUSTOMER")
                    .param("sessionId", String.valueOf(session)),
                cookie),
            "batchId");
    confirmMapping(cookie, file, CUSTOMER_MAPPING);
    return file;
  }

  @Test
  void 역할을_쓰는_동안과_끝난_뒤에도_공용_연결은_원래_계정을_쓴다() throws Exception {
    HikariDataSource shared = dataSource.unwrap(HikariDataSource.class);
    as(
        MEMBER,
        () -> {
          shared.getHikariPoolMXBean().softEvictConnections();
          assertThat(users(shared, 2)).containsOnly(postgres.getUsername());
          assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
              .isEqualTo(MEMBER);
        });
    assertThat(users(shared, shared.getMaximumPoolSize())).containsOnly(postgres.getUsername());
    assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
        .isEqualTo(postgres.getUsername());
  }

  @Test
  void 역할을_되돌리기_전에_열던_연결이_늦게_들어와도_풀에_제한_역할이_남지_않는다() throws Exception {
    AtomicBoolean hold = new AtomicBoolean();
    CountDownLatch opened = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AbstractDataSource slow =
        new AbstractDataSource() {
          @Override
          public Connection getConnection() throws SQLException {
            Connection connection =
                DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            if (hold.compareAndSet(true, false)) {
              opened.countDown();
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return connection;
          }

          @Override
          public Connection getConnection(String username, String password) {
            throw new UnsupportedOperationException();
          }
        };
    HikariConfig config = new HikariConfig();
    config.setDataSource(slow);
    config.setMaximumPoolSize(2);
    try (HikariDataSource pool = new HikariDataSource(config)) {
      assertThat(users(pool, 2)).containsOnly(postgres.getUsername());
      admin("ALTER ROLE " + postgres.getUsername() + " SET role = '" + MEMBER + "'");
      hold.set(true);
      pool.getHikariPoolMXBean().softEvictConnections();
      assertThat(opened.await(20, TimeUnit.SECONDS)).isTrue();
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
      pool.getHikariPoolMXBean().softEvictConnections();
      release.countDown();
      assertThat(users(pool, 2)).containsOnly(postgres.getUsername());
    } finally {
      release.countDown();
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
    }
  }

  private static List<String> users(DataSource pool, int count) throws SQLException {
    List<Connection> held = new ArrayList<>();
    List<String> users = new ArrayList<>();
    try {
      for (int i = 0; i < count; i++) {
        Connection connection = pool.getConnection();
        held.add(connection);
        try (var statement = connection.createStatement();
            var result = statement.executeQuery("SELECT current_user")) {
          result.next();
          users.add(result.getString(1));
        }
      }
    } finally {
      for (Connection connection : held) {
        connection.close();
      }
    }
    return users;
  }

  private static int version(Path path) {
    String name = path.getFileName().toString();
    if ("apply-trusted-devices.sql".equals(name)) {
      return 53;
    }
    Matcher matcher = VERSION.matcher(name);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }

  private void as(String role, Work work) throws Exception {
    admin("ALTER ROLE " + postgres.getUsername() + " SET role = '" + role + "'");
    reconnect();
    try {
      assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class)).isEqualTo(role);
      work.run();
    } finally {
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
      reconnect();
    }
  }

  private void reconnect() throws SQLException {
    dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
  }

  private static <T extends AbstractMockHttpServletRequestBuilder<T>> T signed(
      T request, Cookie cookie) {
    return request
        .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  private long id(RequestBuilder request, String field) throws Exception {
    var result = mockMvc.perform(request).andExpect(status().is2xxSuccessful()).andReturn();
    return AuthFlowSupport.json(result).get(field).longValue();
  }

  private long startUpload(Cookie cookie, byte[] content) throws Exception {
    long upload =
        id(
            jsonPostAs(
                "/api/import-uploads",
                "{\"fileName\":\"고객.csv\",\"targetType\":\"CUSTOMER\",\"size\":"
                    + content.length
                    + ",\"sha256\":\""
                    + HmacSupport.sha256Hex(content)
                    + "\"}",
                cookie),
            "uploadId");
    mockMvc
        .perform(
            signed(
                put("/api/import-uploads/" + upload + "/parts/0")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .content(content),
                cookie))
        .andExpect(status().isNoContent());
    return upload;
  }

  @Test
  void 회원_서버_권한으로_직원의_가져오기와_일괄_작업과_내보내기가_끝난다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    setSessionAttribute(boss, StepUpState.STEP_UP_UNTIL_ATTRIBUTE, Instant.now().plusSeconds(300));
    as(
        MEMBER,
        () -> {
          long batch = readyPropertyBatch(member, "P-1,합성하나,,,,,,", "P-2,합성둘,,,,,,");
          executeBatch(member, batch);
          assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
          jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
          long job =
              id(
                  jsonPostAs(
                      "/api/bulk-jobs",
                      "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":"
                          + "{\"type\":\"IMPORT_BATCH\",\"batchId\":"
                          + batch
                          + "}}",
                      member),
                  "jobId");
          mockMvc
              .perform(authedGet("/api/bulk-jobs/" + job, member))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.status").value("COMPLETED"))
              .andExpect(jsonPath("$.succeeded").value(2));

          long session = id(jsonPostAs("/api/import-sessions", "{}", member), "sessionId");
          long file = addToSession(member, session, customerCsv("C-1,가람,,,"));
          mockMvc
              .perform(jsonPostAs("/api/import-sessions/" + session + "/execute", "", member))
              .andExpect(status().isOk());
          assertThat(batchStatus(file)).isEqualTo("COMPLETED");

          long upload = startUpload(member, customerCsv("C-2,나래,,,"));
          mockMvc
              .perform(jsonPostAs("/api/import-uploads/" + upload + "/complete", "", member))
              .andExpect(status().isOk());
          mockMvc
              .perform(authedGet("/api/import-uploads/" + upload, member))
              .andExpect(jsonPath("$.status").value("COMPLETED"));

          for (Object version : new Object[] {null, 1}) {
            mockMvc
                .perform(
                    jsonPutAs(
                        "/api/exports/schedule",
                        "{\"enabled\":true,\"frequency\":\"MONTHLY\",\"tables\":[\"PROPERTY\"]}",
                        boss,
                        version))
                .andExpect(status().isOk());
          }

          long export =
              id(
                  jsonPostAs(
                      "/api/exports", "{\"scope\":\"TABLES\",\"tables\":[\"PROPERTY\"]}", boss),
                  "exportId");
          mockMvc
              .perform(authedGet("/api/exports/" + export, boss))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.status").value("COMPLETED"));
        });
  }

  @Test
  void 운영_서버_권한으로는_정리만_하고_직원의_가져오기_권한은_읽지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    long batch = readyPropertyBatch(boss, "P-1,합성하나,,,,,,");
    executeBatch(boss, batch);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
    long job =
        id(
            jsonPostAs(
                "/api/bulk-jobs",
                "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":"
                    + "{\"type\":\"IMPORT_BATCH\",\"batchId\":"
                    + batch
                    + "}}",
                boss),
            "jobId");
    jdbcTemplate.update(
        "UPDATE bulk_job SET finished_at = now() - interval '91 days' WHERE id = ?", job);
    long stuck = readyCustomerBatch(boss, "C-1,가람,,,");
    jdbcTemplate.update(
        "UPDATE import_batch SET status = 'EXECUTING', updated_at = now() - interval '2 hours'"
            + " WHERE id = ?",
        stuck);
    long upload = startUpload(boss, customerCsv("C-2,나래,,,"));
    jdbcTemplate.update(
        "UPDATE import_upload SET updated_at = now() - interval '2 days' WHERE id = ?", upload);
    long export =
        id(
            jsonPostAs("/api/exports", "{\"scope\":\"TABLES\",\"tables\":[\"PROPERTY\"]}", boss),
            "exportId");
    jdbcTemplate.update(
        "UPDATE export_job SET created_at = now() - interval '25 hours',"
            + " file_expires_at = now() - interval '1 hour' WHERE id = ?",
        export);
    jdbcTemplate.update(
        "INSERT INTO export_job (office_id, created_by_membership_id, scope, table_codes, status,"
            + " file_expires_at, recheck_permission, created_at, updated_at) VALUES (?, ?,"
            + " 'TABLES', '[\"PROPERTY\"]'::jsonb, 'PENDING', now() + interval '24 hours', true,"
            + " now(), now())",
        owner.office().getId(),
        owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO export_schedule (office_id, enabled, frequency, table_codes,"
            + " scheduled_by_membership_id, next_run_at, version, created_at, updated_at)"
            + " VALUES (?, true, 'MONTHLY', '[\"PROPERTY\"]'::jsonb, ?, now(), 1, now(), now())",
        owner.office().getId(),
        owner.membership().getId());
    as(
        OPERATOR,
        () -> {
          assertThatThrownBy(
                  () -> jdbcTemplate.queryForList("SELECT id FROM import_permission_event"))
              .isInstanceOf(DataAccessException.class)
              .rootCause()
              .hasMessageContaining("import_permission_event");
          assertThat(purger.purge(Instant.now())).isEqualTo(1);
          assertThat(
                  new ImportStuckBatchRecovery(JdbcClient.create(jdbcTemplate), transactions)
                      .recover())
              .isEqualTo(1);
          new ImportUploadScheduler(uploads, splitter, clock).purge();
          assertThat(scheduleRunner.startDue()).isEqualTo(1);
          assertThat(scheduleRunner.stopBroken()).isZero();
          assertThat(exports.generatePending()).isEqualTo(2);
          assertThat(exports.purgeExpired()).isEqualTo(1);
        });
    assertThat(count("bulk_job")).isZero();
    assertThat(count("bulk_job_item")).isZero();
    assertThat(batchStatus(stuck)).isEqualTo("FAILED");
    assertThat(count("import_upload_part")).isZero();
    assertThat(jdbcTemplate.queryForList("SELECT status FROM export_job ORDER BY id", String.class))
        .containsOnly("COMPLETED");
  }

  @Test
  void 직원_작업을_이어받는_주기_처리는_운영_서버에서_켜지지_않는다() {
    assertThat(new StaffWorkRuntime("OPERATOR", true).polls()).isFalse();
    assertThat(new StaffWorkRuntime("OPERATOR", true).canRunStaffWork()).isFalse();
    assertThat(new StaffWorkRuntime("MEMBER", false).polls()).isTrue();
    assertThat(new StaffWorkRuntime("LEGACY", true).polls()).isTrue();
    assertThat(new StaffWorkRuntime("LEGACY", false).polls()).isFalse();
  }
}
