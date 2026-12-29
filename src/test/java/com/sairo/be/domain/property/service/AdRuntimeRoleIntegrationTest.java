package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.OfficeDataPurger;
import com.sairo.be.domain.property.controller.AdIntegrationTestBase;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Import(RuntimeRoleDataSource.Config.class)
class AdRuntimeRoleIntegrationTest extends AdIntegrationTestBase {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final Path PENDING = Path.of("src/test/resources/db/runtime-pending");
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private AdSyncService sync;
  @Autowired private OfficeDataPurger purger;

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
    try (var deployed = Files.list(Path.of("deploy/db-runtime"));
        var pending = Files.list(PENDING)) {
      return Stream.concat(deployed, pending)
          .filter(path -> version(path) > 0)
          .sorted(Comparator.comparingInt(AdRuntimeRoleIntegrationTest::version))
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

  private Connection adminConnection() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private void admin(String sql) throws SQLException {
    try (Connection connection = adminConnection();
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      statement.execute(sql);
    }
  }

  private boolean verified() throws Exception {
    try (Connection connection = adminConnection();
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      String[] steps = Files.readString(PENDING.resolve("verify-v174.sql")).split(";\\s*\\n", 2);
      statement.execute(steps[0]);
      try (var result = statement.executeQuery(steps[1])) {
        return result.next() && result.getBoolean(1);
      }
    }
  }

  private void as(String role, RuntimeRoleDataSource.Work work) throws Exception {
    RuntimeRoleDataSource.as(dataSource, role, work);
  }

  private void denied(String sql) {
    assertThatThrownBy(() -> jdbcTemplate.update(sql))
        .isInstanceOf(DataAccessException.class)
        .rootCause()
        .hasMessageContaining("permission denied");
  }

  @Test
  void 권한_검증_SQL은_권한이_더해지거나_빠지면_통과하지_않는다() throws Exception {
    assertThat(verified()).isTrue();
    admin("GRANT DELETE ON public.ad_posting_event TO " + MEMBER);
    assertThat(verified()).isFalse();
    admin("REVOKE DELETE ON public.ad_posting_event FROM " + MEMBER);
    assertThat(verified()).isTrue();
    admin("REVOKE DELETE ON public.ad_posting FROM " + OPERATOR);
    assertThat(verified()).isFalse();
  }

  @Test
  void 회원_서버_권한으로_광고_흐름을_끝내고_이력은_고치거나_지우지_못한다() throws Exception {
    as(
        MEMBER,
        () -> {
          saveProfile(property);
          long posting = posted(property, channel);
          mockMvc
              .perform(
                  jsonPostAs(
                      "/api/ad-postings/" + posting + "/inflows",
                      "{\"receivedOn\":\"" + LocalDate.now(ZoneId.of("Asia/Seoul")) + "\"}",
                      agentCookie))
              .andExpect(status().isCreated());
          ok(
              jsonPutAs(
                  "/api/ad-channels/" + channel + "/monthly-counts/2027-01",
                  "{\"reportedCount\":1}",
                  agentCookie,
                  null));
          ok(authedGet("/api/ad-channels/reconciliation?month=2027-01", agentCookie));
          ok(jsonPatchAs("/api/ad-channels/" + channel, "{\"name\":\"새 이름\"}", ownerCookie, 1));
          changeRent(700_000);
          assertThat(statusOf(posting)).isEqualTo("POSTED FIX PRICE");
          act(posting, "withdrawn", "{\"reason\":\"OTHER\"}", agentCookie);
          denied("UPDATE ad_posting_event SET action = 'POSTED'");
          denied("DELETE FROM ad_posting_event");
          denied("DELETE FROM ad_posting");
        });
  }

  @Test
  void 운영자_서버_권한으로_정기_확인과_사무소_파기를_끝낸다() throws Exception {
    saveProfile(property);
    long posting = posted(property, channel);
    jdbcTemplate.update("UPDATE office SET address = '서울특별시 시험구 새길 9' WHERE id = ?", officeId);
    jdbcTemplate.update("UPDATE ad_posting SET checked_at = now() - interval '2 hours'");
    as(
        OPERATOR,
        () -> {
          sync.dueForCheck().forEach(key -> sync.propertyChanged(key.officeId(), key.propertyId()));
          assertThat(statusOf(posting)).isEqualTo("POSTED FIX OFFICE_ADDRESS");
          denied(
              "INSERT INTO ad_channel (office_id, name, format, created_at, updated_at)"
                  + " VALUES (1, '가', 'FIELDS', now(), now())");
          denied("UPDATE property_ad_profile SET headline = '가'");
          purger.execute(officeId, Instant.now());
          assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM ad_posting", Long.class))
              .isZero();
        });
  }
}
