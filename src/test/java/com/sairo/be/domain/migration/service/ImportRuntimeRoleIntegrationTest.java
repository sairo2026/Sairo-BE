package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository;
import com.sairo.be.domain.property.service.PropertyPhotoDeletionScheduler;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
@TestPropertySource(properties = "sairo.export.schedule-enabled=true")
class ImportRuntimeRoleIntegrationTest extends ImportIntegrationTestBase {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private Clock clock;
  @Autowired private ImportRunTransactions transactions;
  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private BulkJobPurger purger;
  @Autowired private PropertyPhotoDeletionRepository photos;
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
    admin(
        new ClassPathResource("db/import-runtime-grants.sql")
            .getContentAsString(StandardCharsets.UTF_8));
  }

  @AfterEach
  void removeRuntimeRoles() throws SQLException {
    admin("DROP OWNED BY " + MEMBER + ", " + OPERATOR);
    admin("DROP ROLE " + MEMBER + ", " + OPERATOR);
    admin("GRANT TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " TO PUBLIC");
  }

  private static List<Path> scripts() throws IOException {
    try (var files = Files.list(Path.of("deploy/db-runtime"))) {
      return files
          .filter(path -> version(path) > 0)
          .sorted(Comparator.comparingInt(ImportRuntimeRoleIntegrationTest::version))
          .toList();
    }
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

  private void as(String role, RuntimeRoleDataSource.Work work) throws Exception {
    RuntimeRoleDataSource.as(dataSource, role, work);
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
          long file =
              id(
                  signed(
                      multipart("/api/import-batches")
                          .file(
                              new MockMultipartFile(
                                  "file", "고객.csv", "text/csv", customerCsv("C-1,가람,,,")))
                          .param("targetType", "CUSTOMER")
                          .param("sessionId", String.valueOf(session)),
                      member),
                  "batchId");
          confirmMapping(member, file, CUSTOMER_MAPPING);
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
  void 사진_삭제_재시도는_운영_서버_권한으로_다른_표를_확인하고_지운다() throws Exception {
    String key = "properties/1/00000000-0000-0000-0000-000000000001.jpg";
    objectStorage.put(key, new byte[] {1}, "image/jpeg");
    jdbcTemplate.update(
        "INSERT INTO deletion_pending_object (target_type, target_id, object_key)"
            + " VALUES ('PROPERTY_PHOTO', 1, ?)",
        key);

    as(OPERATOR, () -> new PropertyPhotoDeletionScheduler(photos, objectStorage).deletePending());

    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(count("deletion_pending_object WHERE target_type = 'PROPERTY_PHOTO'")).isZero();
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
