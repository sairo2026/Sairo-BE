package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.TestcontainersConfiguration;
import com.sairo.be.domain.customer.service.CustomerCommandService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("perf")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(
    properties = {
      "sairo.integrations.kakao-oauth=stub",
      "sairo.launch.member-signup=true",
      "sairo.launch.office-admission=true",
      "sairo.launch.customer-intake=true",
      "sairo.launch.customer-email-verification=true",
      "kakao.admin-key=test-admin-key",
      "kakao.app-id=1234567",
      "sairo.migration.import-executor=sync",
      "sairo.support.scan-dispatch=manual",
      "server.address=127.0.0.1"
    })
class ColdWriteProbeTest extends CustomerIntegrationTestBase {

  private static final Duration EXTRA = Duration.ofSeconds(10);
  private static final int WRITES = 10;

  @LocalServerPort private int port;
  @Autowired private CustomerCommandService commandService;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ObjectMapper objectMapper;

  private final HttpClient http =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

  @Test
  void 예열_방식별로_첫_쓰기_시간을_잰다() throws Exception {
    String mode = System.getenv().getOrDefault("COLD_WRITE_MODE", "off");
    var other = newStaff(OfficeMembershipRole.OWNER);
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long manager = owner.membership().getId();
    long target = insertRow(owner.office().getId(), manager);
    long rollbackTarget = insertRow(other.office().getId(), other.membership().getId());
    Cookie cookie = session(owner.user().getId(), manager, owner.office().getId());
    Cookie absent = session(-1L, -1L, -1L);
    long rowsBefore = count();

    int extra = warm(mode, absent, other, rollbackTarget);

    assertThat(count()).isEqualTo(rowsBefore);
    List<Double> posts = new ArrayList<>();
    List<Double> patches = new ArrayList<>();
    for (int i = 0; i < WRITES; i++) {
      long version = customerVersion(target);
      patches.add(timed("PATCH", "/api/customers/" + target, memo(i), cookie, version, 200));
      posts.add(
          timed(
              "POST",
              "/api/customers",
              customerBody("첫저장" + i, null, manager, ""),
              cookie,
              0,
              201));
    }
    System.out.printf(
        Locale.ROOT, "COLDWRITE mode=%s extra=%d patch=%s post=%s%n", mode, extra, patches, posts);
  }

  private int warm(
      String mode,
      Cookie absent,
      com.sairo.be.support.fixture.TestData.Staff other,
      long rollbackTarget)
      throws Exception {
    if (mode.equals("off")) {
      return 0;
    }
    StaffPrincipal principal =
        new StaffPrincipal(
            other.user().getId(),
            other.membership().getId(),
            other.office().getId(),
            "예열",
            StaffRole.OWNER);
    var rollback = new TransactionTemplate(transactionManager);
    long version = customerVersion(rollbackTarget);
    long deadline = System.nanoTime() + EXTRA.toNanos();
    int rounds = 0;
    while (System.nanoTime() < deadline) {
      switch (mode) {
        case "current" -> {
          send("POST", "/api/customers", "{}", absent, 1);
          send("PATCH", "/api/customers/0", memo(rounds), absent, 1);
        }
        case "valid" -> {
          send("POST", "/api/customers", customerBody("예열", null, -1, ""), absent, 1);
          send("PATCH", "/api/customers/0", memo(rounds), absent, 1);
        }
        case "rollback" -> {
          JsonNode create =
              objectMapper.readTree(customerBody("예열", null, other.membership().getId(), ""));
          JsonNode update = objectMapper.readTree(memo(rounds));
          rollback.executeWithoutResult(
              status -> {
                status.setRollbackOnly();
                commandService.create(principal, create, null);
                commandService.update(principal, rollbackTarget, version, update);
              });
        }
        default -> throw new IllegalArgumentException(mode);
      }
      rounds++;
    }
    return rounds;
  }

  private double timed(
      String method, String path, String body, Cookie cookie, long version, int expected)
      throws Exception {
    long started = System.nanoTime();
    int status = send(method, path, body, cookie, version);
    double elapsed = Math.round((System.nanoTime() - started) / 100_000.0) / 10.0;
    assertThat(status).isEqualTo(expected);
    return elapsed;
  }

  private int send(String method, String path, String body, Cookie cookie, long version)
      throws Exception {
    return http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header(
                    "Cookie",
                    cookie.getName()
                        + "="
                        + cookie.getValue()
                        + "; XSRF-TOKEN="
                        + AuthFlowSupport.CSRF_VALUE)
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
                .header("If-Match", Long.toString(version))
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.discarding())
        .statusCode();
  }

  private Cookie session(long userId, long membershipId, long officeId) {
    return sessions.cookie(
        sessions.createMemberSession(
            new StaffPrincipal(userId, membershipId, officeId, "계측", StaffRole.OWNER),
            Instant.now(),
            Instant.now()));
  }

  private long insertRow(long officeId, long managerId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until) VALUES (?, '기존', ?, '직접 입력', '상담',"
            + " now() + interval '1 year') RETURNING id",
        Long.class,
        officeId,
        managerId);
  }

  private long count() {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class);
  }

  private static String memo(int value) {
    return "{\"memo\":\"계측 " + value + "\"}";
  }
}
