package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.contract.notice-timing-enabled=true",
      "sairo.contract.followup-extended-enabled=true",
      "sairo.contract.followup-extended-from=2020-01-01"
    })
class ContractScheduleRuntimeRoleIntegrationTest extends ContractIntegrationTestBase {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final Path DEPLOYED = Path.of("deploy/db-runtime");
  private static final Path VERIFY = DEPLOYED.resolve("verify-v150.sql");
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  @FunctionalInterface
  private interface Work {
    void run() throws Exception;
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private ContractFollowupService followupService;
  @Autowired private ContractExpiryNoticeService expiryNotices;
  @Autowired private ContractScheduleNoticeService scheduleNotices;

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private void admin(String sql) throws SQLException {
    try (Connection connection = connect();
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
    try (var deployed = Files.list(DEPLOYED)) {
      return deployed
          .filter(path -> version(path) > 0)
          .sorted(Comparator.comparingInt(ContractScheduleRuntimeRoleIntegrationTest::version))
          .toList();
    }
  }

  private static int version(Path path) {
    Matcher matcher = VERSION.matcher(path.getFileName().toString());
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }

  private boolean verified() throws Exception {
    try (Connection connection = connect();
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      String[] steps = Files.readString(VERIFY).split(";\\s*\\n", 2);
      statement.execute(steps[0]);
      try (var result = statement.executeQuery(steps[1])) {
        return result.next() && result.getBoolean(1);
      }
    }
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

  @Test
  void 검증_SQL은_권한이_정한_것과_다르면_통과하지_않는다() throws Exception {
    assertThat(verified()).isTrue();

    admin("REVOKE UPDATE ON public.contract_notice_timing FROM " + MEMBER);
    assertThat(verified()).isFalse();
    admin("GRANT UPDATE ON public.contract_notice_timing TO " + MEMBER);
    assertThat(verified()).isTrue();

    admin("GRANT INSERT ON public.contract_notice_timing TO " + OPERATOR);
    assertThat(verified()).isFalse();
  }

  @Test
  void 배포하는_색인_SQL은_없는_색인을_모두_다시_만든다() throws Exception {
    Pattern create = Pattern.compile("^CREATE INDEX CONCURRENTLY IF NOT EXISTS (\\w+) .*");
    List<Matcher> builds =
        Files.readString(DEPLOYED.resolve("build-v150.sql"))
            .lines()
            .map(create::matcher)
            .filter(Matcher::matches)
            .toList();
    assertThat(builds).hasSize(2);
    try {
      for (Matcher build : builds) {
        admin("DROP INDEX public." + build.group(1));
        assertThat(verified()).isFalse();
      }
    } finally {
      for (Matcher build : builds) {
        admin(build.group());
      }
    }
    assertThat(verified()).isTrue();
  }

  @Test
  void 회원_권한으로_일정을_바꾸고_운영_권한으로_업무와_알림을_만든다() throws Exception {
    long[] contract = new long[1];
    as(
        MEMBER,
        () -> {
          mockMvc
              .perform(
                  jsonPutAs(
                      "/api/offices/current/contract-notice-timings/BALANCE",
                      "{\"leadDays\":[7]}",
                      ownerCookie,
                      null))
              .andExpect(status().isOk());
          contract[0] = createJeonse(property, today().plusDays(7), today().plusYears(2));
          long schedule =
              AuthFlowSupport.json(
                      mockMvc
                          .perform(
                              jsonPostAs(
                                  "/api/contracts/" + contract[0] + "/payment-schedules",
                                  "{\"installmentType\":\"BALANCE\",\"sequenceNo\":1,"
                                      + "\"scheduledDate\":\""
                                      + today().plusDays(7)
                                      + "\",\"scheduledAmount\":1000000}",
                                  ownerCookie))
                          .andExpect(status().isCreated())
                          .andReturn())
                  .get("scheduleId")
                  .longValue();
          mockMvc
              .perform(
                  jsonPostAs(
                      "/api/payment-schedules/" + schedule + "/transactions",
                      "{\"actualAmount\":1000000,\"actualDate\":\"" + today() + "\"}",
                      ownerCookie))
              .andExpect(status().isCreated());
        });
    jdbcTemplate.update(
        "INSERT INTO contract_payment_schedule (contract_id, installment_type, sequence_no,"
            + " scheduled_date, scheduled_amount) VALUES (?, 'BALANCE', 2, ?, 500000)",
        contract[0],
        Date.valueOf(today().plusDays(7)));
    jdbcTemplate.update(
        "DELETE FROM task WHERE source_id = ? AND source_type = 'CONTRACT_MOVE_IN'", contract[0]);

    as(
        OPERATOR,
        () -> {
          assertThat(followupService.createExtendedDue()).isEqualTo(1);
          expiryNotices.publishDue();
          assertThat(scheduleNotices.publishDue()).isPositive();
        });

    assertThat(text("SELECT settlement_status FROM contract WHERE id = ?", contract[0]))
        .isEqualTo("PARTIAL");
    assertThat(
            longValue(
                "SELECT count(*) FROM task WHERE source_id = ? AND status = 'TODO' AND source_type"
                    + " IN ('CONTRACT_BALANCE','CONTRACT_MOVE_IN')",
                contract[0]))
        .isEqualTo(2);
  }
}
