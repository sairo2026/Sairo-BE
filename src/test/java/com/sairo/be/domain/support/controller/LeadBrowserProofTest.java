package com.sairo.be.domain.support.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.support.service.EnterpriseLeadNotificationService;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@EnabledIfEnvironmentVariable(named = "LEAD_BROWSER_FE_CHECKOUT", matches = ".+")
@TestPropertySource(
    properties = {
      "server.address=127.0.0.1",
      "server.port=18089",
      "sairo.billing.launch-offer-published=true",
      "sairo.support.lead-notify-email=lead-desk@example.invalid",
      "sairo.batch.enabled=false"
    })
class LeadBrowserProofTest extends OpsIntegrationTestBase {
  @Autowired private EnterpriseLeadNotificationService notifications;
  @LocalServerPort private int backendPort;

  @Test
  void browserSavesOneLeadAndAnAllowedOperatorReadsIt(@TempDir Path temporary) throws Exception {
    assertThat(backendPort).isEqualTo(18089);
    var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    int health = status(client, "http://127.0.0.1:18089/actuator/health");
    if (health != 200) {
      throw new IllegalStateException("BE_DIRECT_HEALTH_STATUS=" + health);
    }
    new BillingFixtures(jdbcTemplate).purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
          (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
           vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at, approval_reference)
        SELECT p.code, 1, p.member_limit, p.monthly_amount_won, true, 1000, t.terms_code,
               t.terms_version, t.content_hash, greatest(t.effective_at, now() - interval '1 minute'),
               'ISOLATED-LEAD-PROOF'
          FROM billing_seat_plan p CROSS JOIN terms_catalog t
         WHERE p.code IN ('PERSONAL', 'PRO', 'BUSINESS') AND t.terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
    var operator = createOperator("lead-proof-operator", "Synthetic operator", OperatorRole.SUPPORT);
    var session = operatorSession(operator);
    Path frontend = Path.of(System.getenv("LEAD_BROWSER_FE_CHECKOUT")).toAbsolutePath();
    var next =
        new ProcessBuilder("npm", "run", "start", "--", "--hostname", "127.0.0.1", "--port", "3100")
            .directory(frontend.toFile())
            .redirectErrorStream(true)
            .redirectOutput(temporary.resolve("next.log").toFile());
    next.environment().put("API_PROXY_TARGET", "http://127.0.0.1:18089");
    next.environment().put("NEXT_PUBLIC_API_MOCKING", "disabled");
    next.environment().put("NEXT_PUBLIC_DEMO_MODE", "disabled");
    Process server = next.start();
    try {
      waitForFrontend(client, server, temporary.resolve("next.log"));
      Path script = Path.of("src/test/resources/perf/lead-browser-proof.cjs").toAbsolutePath();
      Path result = temporary.resolve("browser.json");
      var chromium =
          new ProcessBuilder("node", script.toString(), frontend.toString(), result.toString())
              .inheritIO()
              .redirectInput(ProcessBuilder.Redirect.PIPE)
              .start();
      try (var input = chromium.getOutputStream()) {
        input.write(session.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
      assertThat(chromium.waitFor(3, TimeUnit.MINUTES)).isTrue();
      assertThat(chromium.exitValue()).isZero();
      long leadId = Long.parseLong(Files.readString(result).trim());
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM enterprise_lead WHERE id = ?", Long.class, leadId))
          .isEqualTo(1);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM enterprise_lead_notification WHERE lead_id = ?",
                  Long.class,
                  leadId))
          .isEqualTo(1);
      notifications.deliverDue();
      notifications.deliverDue();
      assertThat(mailSender.sent()).hasSize(1);
      assertThat(mailSender.sent().getFirst().to()).isEqualTo("lead-desk@example.invalid");
      System.out.println("LEAD_BROWSER_PASS: HTTP 201 and duplicate reuse, operator list/detail, one stub delivery");
    } finally {
      server.descendants().forEach(ProcessHandle::destroy);
      server.destroy();
    }
  }

  private static int status(HttpClient client, String url) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(4)).build();
    try {
      return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    } catch (java.io.IOException pending) {
      return 0;
    }
  }

  private static void waitForFrontend(HttpClient client, Process server, Path startupLog)
      throws Exception {
    Instant deadline = Instant.now().plusSeconds(40);
    int page = 0;
    while (server.isAlive() && Instant.now().isBefore(deadline)) {
      page = status(client, "http://127.0.0.1:3100/login");
      if (page == 200) {
        int proxied = status(client, "http://127.0.0.1:3100/api/public/launch-offer");
        if (proxied == 200) {
          return;
        }
        throw new IllegalStateException("FE_BACKEND_PROXY_STATUS=" + proxied);
      }
      Thread.sleep(300);
    }
    String log = Files.exists(startupLog) ? Files.readString(startupLog) : "";
    throw new IllegalStateException(
        "FE_PAGE_STATUS="
            + page
            + " NEXT_RUNNING="
            + server.isAlive()
            + " NEXT_ADDRESS_IN_USE="
            + log.contains("EADDRINUSE")
            + " NEXT_NO_BUILD="
            + log.contains("production build")
            + " NEXT_READY_MARKER="
            + log.contains("Ready"));
  }
}
