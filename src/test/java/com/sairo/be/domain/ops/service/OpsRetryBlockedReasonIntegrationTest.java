package com.sairo.be.domain.ops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
class OpsRetryBlockedReasonIntegrationTest extends OpsConsoleTestBase {

  private static final String MEMBER = "sairo_member_runtime";
  private static final String OPERATOR = "sairo_operator_runtime";
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private OpsRetryBlockedReasonService reasons;
  @Autowired private BillingQueryRepository queries;
  @MockitoSpyBean private InvoiceIssuer invoiceIssuer;

  private record PastDue(long officeId, long subscriptionId, long consentId) {}

  private PastDue pastDueWithoutConsent() {
    TestData.Staff owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    Instant due = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
    long subscriptionId =
        fixtures
            .subscription(officeId)
            .status("PAST_DUE_GRACE")
            .period(due.minus(30, ChronoUnit.DAYS), due)
            .pastDueSince(due)
            .insert();
    long consentId =
        fixtures.consent(subscriptionId, owner.user().getId(), officeId, 39_900, 3_627, 39_900);
    fixtures
        .invoice(officeId, subscriptionId, consentId)
        .status("FAILED")
        .period(due, due.plus(30, ChronoUnit.DAYS))
        .insert();
    jdbcTemplate.update(
        "UPDATE subscription_purchase_consent SET agreed = false WHERE id = ?", consentId);
    return new PastDue(officeId, subscriptionId, consentId);
  }

  @Test
  void 사무소_상세는_다시_결제할_수_없는_까닭을_보여_주고_계산이_실패해도_열린다() throws Exception {
    PastDue office = pastDueWithoutConsent();
    var support = sessionOf(operator("지원", OperatorRole.SUPPORT));
    String path = "/api/ops/offices/" + office.officeId();

    mockMvc
        .perform(get(path).cookie(support))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.subscription.retryBlockedReason").value("NEW_CONSENT_REQUIRED"));

    doThrow(new IllegalStateException("계산 실패"))
        .when(invoiceIssuer)
        .retryBlockedReasonShownToOwner(any(), any());
    mockMvc
        .perform(get(path).cookie(support))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.subscription.status").value("PAST_DUE_GRACE"))
        .andExpect(jsonPath("$.subscription.retryBlockedReason").value("UNKNOWN"));
  }

  @Test
  void 이용_기간_끝과_미납_시각이_비어도_사무소_상세가_열리고_결제일을_알_수_없다고_알린다() throws Exception {
    PastDue office = pastDueWithoutConsent();
    jdbcTemplate.update(
        "UPDATE subscription SET current_period_end = NULL, past_due_since = NULL WHERE id = ?",
        office.subscriptionId());

    mockMvc
        .perform(
            get("/api/ops/offices/" + office.officeId())
                .cookie(sessionOf(operator("지원", OperatorRole.SUPPORT))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.subscription.status").value("PAST_DUE_GRACE"))
        .andExpect(jsonPath("$.subscription.retryBlockedReason").value("BILLING_DAY_CHANGED"));
  }

  @Test
  void 저장소의_권한_파일만_적용한_OPS_계정으로도_까닭을_읽는다() throws Exception {
    PastDue office = pastDueWithoutConsent();
    try {
      for (String role : List.of(MEMBER, OPERATOR)) {
        admin("CREATE ROLE " + role + " LOGIN NOINHERIT");
      }
      admin("REVOKE CREATE, TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
      try (var deployed = Files.list(Path.of("deploy/db-runtime"))) {
        for (Path script :
            deployed
                .filter(path -> version(path) > 0)
                .sorted(Comparator.comparingInt(OpsRetryBlockedReasonIntegrationTest::version))
                .toList()) {
          admin(Files.readString(script));
        }
      }
      admin("ALTER ROLE " + postgres.getUsername() + " SET role = '" + OPERATOR + "'");
      reconnect();

      assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
          .isEqualTo(OPERATOR);
      assertThat(reasons.find(office.officeId())).isEqualTo("NEW_CONSENT_REQUIRED");
      assertThat(
              queries.launchRenewalInvoiceProofMissing(
                  office.officeId(), Instant.now(), office.consentId(), Instant.now()))
          .isFalse();
      assertThat(queries.consentNamesAnotherBillingDay(office.consentId(), Instant.now()))
          .isFalse();
      assertThat(queries.latestConsentIsFlatRatePaid(office.subscriptionId())).isFalse();
      assertThat(queries.hasLaunchRefundClosure(office.officeId(), office.subscriptionId()))
          .isFalse();
    } finally {
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
      reconnect();
      for (String role : List.of(MEMBER, OPERATOR)) {
        admin("DROP OWNED BY " + role);
        admin("DROP ROLE " + role);
      }
      admin("GRANT TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " TO PUBLIC");
    }
  }

  private static int version(Path script) {
    String name = script.getFileName().toString();
    if ("apply-trusted-devices.sql".equals(name)) {
      return 53;
    }
    Matcher matcher = VERSION.matcher(name);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }

  private void admin(String sql) throws SQLException {
    try (var connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      statement.execute(sql);
    }
  }

  private void reconnect() throws SQLException {
    dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
  }
}
