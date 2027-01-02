package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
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

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.repository.PropertyActivationRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PropertyPhotoDeletionScheduler;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
@TestPropertySource(
    properties = {
      "sairo.export.schedule-enabled=true",
      "sairo.batch.enabled=false",
      "sairo.property-activation.enabled=true"
    })
class ImportRuntimeRoleIntegrationTest extends ImportIntegrationTestBase {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final Path DEPLOYED = Path.of("deploy/db-runtime");
  private static final List<Integer> BUNDLE = List.of(139, 140, 141, 142, 143, 144, 145);
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  private static final class Crash extends Error {
    private Crash() {
      super("합성 중단", null, false, false);
    }
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private Clock clock;
  @MockitoSpyBean private ImportRunTransactions transactions;
  @MockitoSpyBean private BulkJobProcessor processor;
  @Autowired private StaffWorkPoller poller;
  @Autowired private BulkJobRepository bulkJobs;
  @Autowired private BulkJobRunner bulkRunner;
  @Autowired private PropertyActivationRepository activations;
  @Autowired private PropertyActivationProcessor activationProcessor;
  @Autowired private ImportSupportJdbcRepository members;
  @Autowired private ImportRunResumer importRuns;
  @Autowired private ImportSessionRepository sessions;
  @Autowired private ImportSessionRunner sessionRunner;
  @Autowired private ImportJobExecutor executor;
  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private BulkJobPurger purger;
  @Autowired private PendingFiles photos;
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
    for (String validation : validations("build-v154.sql")) {
      admin(validation);
    }
  }

  @AfterEach
  void removeRuntimeRoles() throws SQLException {
    admin("DROP OWNED BY " + MEMBER + ", " + OPERATOR);
    admin("DROP ROLE " + MEMBER + ", " + OPERATOR);
    admin("GRANT TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " TO PUBLIC");
  }

  private static List<Path> scripts() throws IOException {
    try (var deployed = Files.list(DEPLOYED)) {
      return deployed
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
  void 배포하는_검증_SQL은_권한과_열과_색인이_맞을_때만_통과한다() throws Exception {
    for (String name :
        List.of(
            "139", "140", "141", "142", "143-index", "143", "144", "145", "151", "154", "161")) {
      assertThat(verified(DEPLOYED.resolve("verify-v" + name + ".sql"))).as(name).isTrue();
    }
    admin("GRANT UPDATE (status) ON public.bulk_job TO " + OPERATOR);
    assertThat(verified(DEPLOYED.resolve("verify-v139.sql"))).isFalse();
    admin("REVOKE INSERT ON public.import_session FROM " + MEMBER);
    assertThat(verified(DEPLOYED.resolve("verify-v142.sql"))).isFalse();
    admin("GRANT UPDATE (membership_id) ON public.recent_record TO " + MEMBER);
    assertThat(verified(DEPLOYED.resolve("verify-v151.sql"))).isFalse();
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
      assertThat(verified(DEPLOYED.resolve("verify-v145.sql"))).isFalse();
    } finally {
      admin("ALTER TABLE public.notification VALIDATE CONSTRAINT " + name);
    }
    assertThat(verified(DEPLOYED.resolve("verify-v145.sql"))).isTrue();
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
        assertThat(verified(DEPLOYED.resolve("verify-v145.sql"))).as(name).isFalse();
      } finally {
        admin(table + "VALIDATE CONSTRAINT " + name);
      }
      assertThat(verified(DEPLOYED.resolve("verify-v145.sql"))).as(name).isTrue();
    }
  }

  @Test
  void 배포_검증은_이름이_같아도_내용이_다른_제약과_트리거를_거부한다() throws Exception {
    for (int version : List.of(145, 146, 147, 149, 161, 166, 167)) {
      assertThat(verifiedAfter(version, "SELECT 1")).as("V" + version).isTrue();
    }
    for (var target :
        List.of(
            List.of("145", "export_job", "export_job_status_check", "status <> 'CANCELLED'"),
            List.of("145", "export_job", "ck_export_job_period", "period_to IS NOT NULL OR true"),
            List.of(
                "145",
                "notification",
                "notification_notification_type_check",
                "notification_type <> 'EXPORT_SCHEDULE'"),
            List.of(
                "145",
                "export_audit_event",
                "export_audit_event_action_check",
                "action <> 'SCHEDULE_STOPPED'"),
            List.of(
                "145",
                "export_audit_event",
                "ck_export_audit_event_job",
                "action <> 'SCHEDULE_STOPPED'"),
            List.of("145", "import_upload", "import_upload_kind_check", "kind <> 'OTHER'"),
            List.of("145", "import_upload", "ck_import_upload_owner", "kind <> 'OTHER'"),
            List.of("146", "work_edit_event", "work_edit_event_target_type_check", "true"),
            List.of(
                "166", "import_upload", "import_upload_kind_check", "kind IN ('PROPERTY_PHOTO')"),
            List.of("146", "work_edit_event", "work_edit_event_target_id_check", "true"),
            List.of("146", "work_edit_event", "work_edit_event_version_check", "true"),
            List.of("146", "work_edit_event", "ck_work_edit_fields", "true"),
            List.of("167", "demand_match_exclusion", "demand_match_exclusion_reason_check", "true"),
            List.of("167", "demand_match_exclusion", "demand_match_exclusion_check", "true"))) {
      int version = Integer.parseInt(target.get(0));
      String name = target.get(2);
      String replace =
          "ALTER TABLE public."
              + target.get(1)
              + " DROP CONSTRAINT "
              + name
              + ", ADD CONSTRAINT "
              + name
              + " ";
      String definition =
          jdbcTemplate.queryForObject(
              "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                  + " WHERE conrelid = to_regclass('public.' || ?) AND conname = ?",
              String.class,
              target.get(1),
              name);
      assertThat(verifiedAfter(version, replace + definition)).as(definition).isTrue();
      assertThat(verifiedAfter(version, replace + "CHECK (" + target.get(3) + ")"))
          .as(name)
          .isFalse();
    }
    for (var guard :
        List.of(
            List.of(
                "147",
                "billing_guard_launch_paid_promotion_benefit",
                "billing_launch_paid_promotion_benefit",
                "i.paid_at = NEW.paid_period_starts_at"
                    + " i.billing_period_end = NEW.paid_period_ends_at"
                    + " i.paid_at <= NEW.recorded_at"),
            List.of(
                "149",
                "billing_guard_first_paid_service_period",
                "billing_invoice",
                "service_period_end paid_at Asia/Seoul"))) {
      int version = Integer.parseInt(guard.get(0));
      String name = guard.get(1);
      assertThat(
              verifiedAfter(
                  version,
                  "CREATE OR REPLACE FUNCTION public."
                      + name
                      + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN /* "
                      + guard.get(3)
                      + " */ RETURN NEW; END; $$"))
          .as(name)
          .isFalse();
      assertThat(
              verifiedAfter(
                  version,
                  "DROP TRIGGER "
                      + name
                      + " ON public."
                      + guard.get(2)
                      + "; CREATE TRIGGER "
                      + name
                      + " AFTER INSERT ON public."
                      + guard.get(2)
                      + " FOR EACH ROW EXECUTE FUNCTION public."
                      + name
                      + "()"))
          .as(name)
          .isFalse();
    }
  }

  @Test
  void 사진_나눠_올리기_검증은_기본값과_색인과_확인_함수의_내용과_권한이_다르면_거부한다() throws Exception {
    String used = "public.sairo_stored_file_in_use(text)";
    for (String change :
        List.of(
            "ALTER TABLE public.import_upload ALTER COLUMN kind DROP DEFAULT",
            "ALTER TABLE public.deletion_pending_object ALTER COLUMN attempt_count SET DEFAULT 1",
            "DROP INDEX public.ix_property_photo_object_key",
            "DROP INDEX public.ix_property_photo_object_key; CREATE INDEX"
                + " ix_property_photo_object_key ON public.property_photo (object_key, id)",
            "GRANT EXECUTE ON FUNCTION " + used + " TO PUBLIC",
            "REVOKE EXECUTE ON FUNCTION " + used + " FROM " + MEMBER,
            "ALTER FUNCTION " + used + " SECURITY INVOKER",
            "CREATE OR REPLACE FUNCTION public.sairo_stored_file_in_use(p_key text)"
                + " RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER"
                + " SET search_path = pg_catalog, pg_temp AS $$ SELECT false $$")) {
      assertThat(verifiedAfter(166, change)).as(change).isFalse();
    }
  }

  @Test
  void 추천_제외_검증은_실제로_쓰는_열보다_넓은_권한을_거부한다() throws Exception {
    String table = "public.demand_match_exclusion";
    for (String change :
        List.of(
            "GRANT UPDATE ON TABLE " + table + " TO " + MEMBER,
            "GRANT UPDATE (reason) ON TABLE " + table + " TO " + MEMBER,
            "REVOKE UPDATE (restored_at) ON TABLE " + table + " FROM " + MEMBER,
            "GRANT USAGE ON SEQUENCE " + table + "_id_seq TO " + MEMBER,
            "GRANT SELECT ON TABLE " + table + " TO " + OPERATOR)) {
      assertThat(verifiedAfter(167, change)).as(change).isFalse();
    }
  }

  @Test
  void 추천_제외_검증은_기본값과_번호_매기기와_기본_키가_다르면_거부한다() throws Exception {
    String table = "ALTER TABLE public.demand_match_exclusion ";
    String withoutKey = table + "DROP CONSTRAINT demand_match_exclusion_pkey";
    for (String change :
        List.of(
            table + "ALTER COLUMN restored_at SET DEFAULT now()",
            table + "ALTER COLUMN excluded_at SET DEFAULT now()",
            table + "ALTER COLUMN reason SET DEFAULT 'OTHER'",
            table + "ALTER COLUMN id SET GENERATED ALWAYS",
            table + "ALTER COLUMN id DROP IDENTITY",
            withoutKey,
            withoutKey
                + ", ADD CONSTRAINT demand_match_exclusion_pkey PRIMARY KEY (id, office_id)")) {
      assertThat(verifiedAfter(167, change)).as(change).isFalse();
    }
  }

  @Test
  void 나눠_올리기_종류의_검증은_사진을_더하기_전과_뒤에_모두_통과하고_기본값이_없으면_모두_거부한다() throws Exception {
    String withoutFunction = "DROP FUNCTION public.sairo_stored_file_in_use(text);";
    String before =
        withoutFunction
            + " ALTER TABLE public.import_upload DROP CONSTRAINT import_upload_kind_check,"
            + " ADD CONSTRAINT import_upload_kind_check CHECK"
            + " (kind IN ('IMPORT', 'CONTRACT_DOCUMENT', 'REGISTRATION_EVIDENCE'));";
    String withoutDefault = "ALTER TABLE public.import_upload ALTER COLUMN kind DROP DEFAULT";

    assertThat(verifiedAfter(145, before)).as("V166 전").isTrue();
    assertThat(verifiedAfter(145, "SELECT 1")).as("V166 뒤").isTrue();
    assertThat(verifiedAfter(145, before + withoutDefault)).as("V166 전 기본값 없음").isFalse();
    assertThat(verifiedAfter(145, withoutDefault)).as("V166 뒤 기본값 없음").isFalse();
    assertThat(verifiedAfter(145, withoutFunction)).as("V166을 되돌렸는데 사진 종류가 남음").isFalse();
  }

  private boolean verifiedAfter(int version, String change) throws Exception {
    try (Connection connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE NONE");
      statement.execute("SET LOCAL lock_timeout = '3s'");
      statement.execute(change);
      String[] steps =
          Files.readString(DEPLOYED.resolve("verify-v" + version + ".sql")).split(";\\s*\\n", 2);
      statement.execute(steps[0]);
      try (var result = statement.executeQuery(steps[1])) {
        return result.next() && result.getBoolean(1);
      } finally {
        connection.rollback();
      }
    }
  }

  @Test
  void 검사_조건을_더하는_이전과_확인하는_이전은_나뉘어_있다() throws IOException {
    Pattern validated = Pattern.compile("VALIDATE CONSTRAINT (\\w+)");
    try (var migrations = Files.list(Path.of("src/main/resources/db/migration"))) {
      for (Path migration : migrations.toList()) {
        String name = migration.getFileName().toString();
        if (Integer.parseInt(name.substring(1, name.indexOf("__"))) < BUNDLE.getFirst()) {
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
    Pattern created = Pattern.compile("CREATE TABLE public\\.(\\w+)");
    Pattern altered = Pattern.compile("^\\s*ALTER TABLE public\\.(\\w+)");
    Pattern added = Pattern.compile("ADD CONSTRAINT \\w+\\s+CHECK");
    List<String> statements = new ArrayList<>();
    Set<String> fresh = new HashSet<>();
    try (var migrations = Files.list(Path.of("src/main/resources/db/migration"))) {
      for (Path migration : migrations.toList()) {
        String name = migration.getFileName().toString();
        if (!BUNDLE.contains(Integer.parseInt(name.substring(1, name.indexOf("__"))))) {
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
  void 배포_도구는_이_묶음의_모든_버전을_적용하고_검증하고_되돌려_볼_수_있다() throws IOException {
    String tool = Files.readString(DEPLOYED.resolve("split-apply.sh")).replace("\r", "");
    Matcher covered = Pattern.compile("(?m)^COVERED_THROUGH=(\\d+)$").matcher(tool);
    assertThat(covered.find()).isTrue();
    assertThat(Integer.parseInt(covered.group(1))).isGreaterThanOrEqualTo(BUNDLE.getLast());
    for (int version : BUNDLE) {
      assertThat(DEPLOYED.resolve("verify-v" + version + ".sql")).exists();
      assertThat(DEPLOYED.resolve("rollback-v" + version + ".sql")).exists();
      assertThat(tool).contains("(WHERE version = '" + version + "')");
    }
    try (var files = Files.list(DEPLOYED)) {
      assertThat(
              files
                  .map(path -> path.getFileName().toString())
                  .filter(name -> name.matches("(?:apply|build)-v1(?:39|4[0-5])\\.sql"))
                  .map(name -> name.replace(".sql", "")))
          .containsExactlyInAnyOrder(
              "apply-v139", "apply-v141", "apply-v142", "build-v143", "apply-v144", "build-v145")
          .allMatch(tool::contains);
    }
  }

  @Test
  void 배포하는_색인_SQL은_없는_색인을_모두_다시_만든다() throws Exception {
    rebuild("build-v143.sql", 7, "verify-v143-index.sql");
    rebuild("build-v145.sql", 2, "verify-v145.sql");
    rebuild("build-v151.sql", 16, "verify-v151.sql");
    rebuild("build-v154.sql", 7, "verify-v154.sql");
    rebuild("build-v161.sql", 6, "verify-v161.sql");
    rebuild("build-v166.sql", 1, "verify-v166.sql");
  }

  @Test
  void 같은_업무_색인을_만드는_두_이전은_이미_있는_색인을_그대로_받는다() throws Exception {
    Map<String, String> migrations =
        Map.of(
            "161", "V161__add_office_business_contact_phone.sql",
            "169", "V169__cover_first_home_and_property_reads.sql");
    for (String builder : migrations.keySet()) {
      admin("DROP INDEX public.ix_task_related_property");
      for (String version : migrations.keySet()) {
        assertThat(verified(DEPLOYED.resolve("verify-v" + version + ".sql"))).isFalse();
      }
      runScript(DEPLOYED.resolve("build-v" + builder + ".sql"));
      for (var migration : migrations.entrySet()) {
        String sql =
            Files.readString(
                Path.of("src/main/resources/db/migration").resolve(migration.getValue()));
        admin(sql.substring(sql.indexOf("DO $$")));
        runScript(DEPLOYED.resolve("build-v" + migration.getKey() + ".sql"));
        assertThat(verified(DEPLOYED.resolve("verify-v" + migration.getKey() + ".sql")))
            .as("V%s 뒤 V%s", builder, migration.getKey())
            .isTrue();
      }
    }
  }

  @Test
  void 만들다_만_사진_파일_색인은_배포_SQL이_지우고_다시_만든다() throws Exception {
    Path verification = DEPLOYED.resolve("verify-v166.sql");
    admin(
        "UPDATE pg_index SET indisvalid = false"
            + " WHERE indexrelid = 'public.ix_property_photo_object_key'::regclass");
    assertThat(verified(verification)).isFalse();

    runScript(DEPLOYED.resolve("build-v166.sql"));

    assertThat(verified(verification)).isTrue();
  }

  private void runScript(Path script) throws Exception {
    try (Connection connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      StringBuilder sql = new StringBuilder();
      boolean quoted = false;
      for (String line : Files.readAllLines(script)) {
        if (line.equals("\\gexec")) {
          List<String> generated = new ArrayList<>();
          try (var rows = statement.executeQuery(sql.toString())) {
            while (rows.next()) {
              generated.add(rows.getString(1));
            }
          }
          for (String command : generated) {
            statement.execute(command);
          }
          sql.setLength(0);
        } else if (!line.startsWith("\\")) {
          sql.append(line).append('\n');
          quoted ^= line.contains("$$");
          if (!quoted && line.endsWith(";")) {
            statement.execute(sql.toString());
            sql.setLength(0);
          }
        }
      }
      assertThat(sql.toString()).isBlank();
    }
  }

  private static List<String> validations(String script) throws IOException {
    return Files.readString(DEPLOYED.resolve(script))
        .lines()
        .filter(line -> line.matches("ALTER TABLE public\\.\\w+ VALIDATE CONSTRAINT \\w+;"))
        .toList();
  }

  private void rebuild(String script, int expected, String verification) throws Exception {
    Pattern create =
        Pattern.compile("^CREATE (?:UNIQUE )?INDEX CONCURRENTLY IF NOT EXISTS (\\w+) .*");
    List<Matcher> builds =
        Files.readString(DEPLOYED.resolve(script))
            .lines()
            .map(create::matcher)
            .filter(Matcher::matches)
            .toList();
    assertThat(builds).hasSize(expected);
    for (Matcher build : builds) {
      admin("DROP INDEX public." + build.group(1));
    }
    assertThat(verified(DEPLOYED.resolve(verification))).isFalse();
    for (Matcher build : builds) {
      admin(build.group());
    }
    assertThat(verified(DEPLOYED.resolve(verification))).isTrue();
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
              .perform(
                  jsonPostAs(
                      "/api/import-sessions/" + session + "/execute", sessionFiles(file), member))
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

  private StaffWorkPoller memberServer() {
    StaffWorkRuntime runtime = new StaffWorkRuntime("MEMBER", false);
    return new StaffWorkPoller(
        runtime,
        bulkJobs,
        bulkRunner,
        new PropertyActivationRunner(
            activations, activationProcessor, members, runtime, clock, executor, true),
        importRuns,
        sessions,
        sessionRunner,
        uploads,
        splitter,
        clock,
        jdbcTemplate);
  }

  private long activation(Cookie cookie, long batch) throws Exception {
    return id(
        jsonPostAs(
            "/api/property-activations",
            "{\"scope\":{\"type\":\"IMPORT_BATCH\",\"batchId\":" + batch + "}}",
            cookie),
        "activationId");
  }

  @Test
  void 배치를_끈_회원_서버_두_대가_끊긴_활성_등록과_되돌리기를_스스로_이어받아_한_번만_끝낸다() throws Exception {
    Cookie member =
        cookieOf(
            staffIn(newStaff(OfficeMembershipRole.OWNER).office(), OfficeMembershipRole.AGENT));
    as(
        MEMBER,
        () -> {
          long returned = readyPropertyBatch(member, "P-1,돌림하나,,,,,,", "P-2,돌림둘,,,,,,");
          executeBatch(member, returned);
          jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
          long source = activation(member, returned);
          long undo =
              jdbcTemplate.queryForObject(
                  "INSERT INTO property_activation (office_id, kind, status, scope, batch_id,"
                      + " source_activation_id, created_by_membership_id, total_count, created_at,"
                      + " updated_at) SELECT office_id, 'UNDO', 'RUNNING', scope, batch_id, id,"
                      + " created_by_membership_id, 2, now(), now() FROM property_activation"
                      + " WHERE id = ? RETURNING id",
                  Long.class,
                  source);
          long drafts =
              readyPropertyBatch(member, "P-3,새로하나,,,,,,", "P-4,새로둘,,,,,,", "P-5,새로셋,,,,,,");
          executeBatch(member, drafts);
          jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id WHERE name LIKE '새로%'");
          BulkJobProcessor items = AopTestUtils.getUltimateTargetObject(processor);
          doThrow(new Crash())
              .doCallRealMethod()
              .when(items)
              .processItem(any(), any(), anyInt(), argThat(i -> i != null && i.itemNo() == 2));
          long cut = activation(member, drafts);
          Map<String, Object> before = versions();
          jdbcTemplate.update("UPDATE bulk_job SET updated_at = now() - interval '10 minutes'");
          jdbcTemplate.update(
              "UPDATE property_activation SET updated_at = now() - interval '10 minutes'");
          jdbcTemplate.update("DELETE FROM shedlock WHERE name LIKE 'staff-work-%'");

          StaffWorkPoller first = memberServer();
          StaffWorkPoller second = memberServer();
          try {
            first.start();
            second.start();
            await()
                .atMost(Duration.ofSeconds(58))
                .until(
                    () ->
                        jdbcTemplate.queryForObject(
                            "SELECT count(*) = 2 FROM property_activation"
                                + " WHERE id IN (?, ?) AND status = 'COMPLETED'",
                            Boolean.class,
                            undo,
                            cut));
          } finally {
            first.destroy();
            second.destroy();
          }

          assertThat(
                  jdbcTemplate.queryForList(
                      "SELECT name || ' ' || registration_stage FROM property ORDER BY id",
                      String.class))
              .containsExactly(
                  "돌림하나 DRAFT", "돌림둘 DRAFT", "새로하나 ACTIVE", "새로둘 ACTIVE", "새로셋 ACTIVE");
          Map<String, Object> after = versions();
          for (String name : List.of("돌림하나", "돌림둘", "새로둘", "새로셋")) {
            assertThat((Long) after.get(name)).as(name).isEqualTo((Long) before.get(name) + 1);
          }
          assertThat(after.get("새로하나")).isEqualTo(before.get("새로하나"));
        });
  }

  private Map<String, Object> versions() {
    Map<String, Object> found = new HashMap<>();
    jdbcTemplate.query(
        "SELECT name, version FROM property",
        rs -> {
          found.put(rs.getString(1), rs.getLong(2));
        });
    return found;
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

          long drafts = readyPropertyBatch(member, "P-3,합성셋,,,,,,", "P-4,합성넷,,,,,,");
          executeBatch(member, drafts);
          jdbcTemplate.update(
              "UPDATE property SET address = '시험로 ' || id WHERE registration_stage = 'DRAFT'"
                  + " AND name = '합성셋'");
          long activation =
              id(
                  jsonPostAs(
                      "/api/property-activations",
                      "{\"scope\":{\"type\":\"IMPORT_BATCH\",\"batchId\":" + drafts + "}}",
                      member),
                  "activationId");
          mockMvc
              .perform(authedGet("/api/property-activations/" + activation, member))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.status").value("COMPLETED"))
              .andExpect(jsonPath("$.succeeded").value(1))
              .andExpect(jsonPath("$.failed").value(1));
          long undo =
              id(
                  jsonPostAs("/api/property-activations/" + activation + "/undo", "", member),
                  "activationId");
          mockMvc
              .perform(authedGet("/api/property-activations/" + undo, member))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.status").value("COMPLETED"))
              .andExpect(jsonPath("$.succeeded").value(1));

          long session = id(jsonPostAs("/api/import-sessions", "{}", member), "sessionId");
          long file = addToSession(member, session, customerCsv("C-1,가람,,,"));
          mockMvc
              .perform(
                  jsonPostAs(
                      "/api/import-sessions/" + session + "/execute", sessionFiles(file), member))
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
    long activation =
        id(
            jsonPostAs(
                "/api/property-activations",
                "{\"scope\":{\"type\":\"IMPORT_BATCH\",\"batchId\":" + batch + "}}",
                boss),
            "activationId");
    jdbcTemplate.update(
        "UPDATE property_activation SET finished_at = now() - interval '91 days' WHERE id = ?",
        activation);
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
          assertThat(purger.purge(Instant.now())).isEqualTo(2);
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
    assertThat(count("property_activation")).isZero();
    assertThat(count("property_activation_file")).isZero();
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
  void 회원_서버_권한으로_사진을_지워도_읽을_수_없는_계약서_사본의_파일은_남긴다() throws Exception {
    String shared = "properties/1/00000000-0000-0000-0000-000000000001.jpg";
    String unused = "properties/1/00000000-0000-0000-0000-000000000002.jpg";
    jdbcTemplate.update(
        "WITH integration AS (INSERT INTO integration_config (environment, provider, function_code,"
            + " secret_reference_id, masked_connection, retention_policy, contract_status,"
            + " consent_status) VALUES ('TEST', 'mail-provider', 'MAIL', 'secret-ref', 'm***',"
            + " '30일', 'PENDING', 'NOT_REQUIRED') RETURNING id), uploader AS (INSERT INTO"
            + " operator_account (kakao_provider_key, name, status, mfa_enabled,"
            + " totp_secret_encrypted) VALUES ('photo-op', '운영자', 'ACTIVE', true, 'x')"
            + " RETURNING id) INSERT INTO legal_provider_contract_copy (integration_id,"
            + " document_kind, version_label, storage_key, content_sha256, uploaded_by_operator_id)"
            + " SELECT integration.id, 'SERVICE_CONTRACT', 'v1', ?, ?, uploader.id"
            + " FROM integration, uploader",
        shared,
        "a".repeat(64));
    List<PendingFile> deleted = new ArrayList<>();
    for (String key : List.of(shared, unused)) {
      objectStorage.put(key, new byte[] {1}, "image/jpeg");
      deleted.add(new PendingFile(PendingFiles.Kind.PROPERTY_PHOTO, 1, key));
    }

    as(
        MEMBER,
        () -> {
          deleted.forEach(photos::enqueue);
          new PendingFileCleaner(photos, objectStorage).deleteAfterCommit(deleted);
        });

    assertThat(objectStorage.find(shared)).isPresent();
    assertThat(objectStorage.find(unused)).isEmpty();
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
