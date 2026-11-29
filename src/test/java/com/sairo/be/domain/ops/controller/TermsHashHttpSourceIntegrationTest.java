package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.repository.OpsLegalOpsRepository;
import com.sairo.be.domain.ops.service.OpsLegalOpsService;
import com.sairo.be.domain.ops.service.TermsContentHash;
import com.sairo.be.global.port.TermsDocumentReader;
import com.sairo.be.global.port.prod.HttpTermsDocumentReader;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.LegalCatalogFixtures;
import com.sairo.be.support.fixture.LegalSourceFixtures;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** 운영의 HTTP 약관 원문 읽기 수단으로 매일 해시 대조를 끝까지 돌려 실행 기록과 약관별 결과를 확인한다. */
@IntegrationTest
class TermsHashHttpSourceIntegrationTest extends OpsConsoleTestBase {

  private static final String JOBS = "/api/ops/system-jobs";
  private static final String JOB = "ops-terms-hash-check";
  private static final String TOS_1_1 =
      """
      ### 사이로 이용약관

      시행 버전 {버전} / 시행일 {시행일}

      제1조 목적
      """;

  @Autowired private OpsLegalOpsRepository legalOpsRepository;
  @Autowired private OpsAuditLogRepository auditLogRepository;
  @Autowired private SystemJobRunService jobRunService;
  @Autowired private OperatorStepUpState stepUpState;
  @Autowired private Clock clock;

  private final List<HttpServer> servers = new ArrayList<>();
  private Cookie opsSession;
  private Instant now;

  @BeforeEach
  void setUp() {
    opsSession = sessionOf(operator("최운영", OperatorRole.OPS));
    now = Instant.now();
    jdbcTemplate.update("DELETE FROM terms_catalog");
    insertTerms("MARKETING", "1.0", LegalSourceFixtures.MARKETING_1_0_HASH);
    insertTerms("TOS", "1.1", TermsContentHash.of(TOS_1_1));
  }

  @AfterEach
  void stopServers() {
    servers.forEach(server -> server.stop(0));
  }

  private void insertTerms(String code, String version, String hash) {
    jdbcTemplate.update(
        "INSERT INTO terms_catalog (terms_code, terms_version, title, category, required,"
            + " document_url, content_hash, effective_at) VALUES (?, ?, '약관', 'TERMS', true, ?,"
            + " ?, ?)",
        code,
        version,
        "/legal/" + code.toLowerCase(),
        hash,
        Timestamp.from(now.minus(10, ChronoUnit.DAYS)));
  }

  private String legalSource(Map<String, String> bodies) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/legal/source/",
        exchange -> {
          String key = exchange.getRequestURI().getPath().substring("/legal/source/".length());
          String body = bodies.get(key);
          if (body == null) {
            exchange.sendResponseHeaders(404, -1);
          } else {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
          exchange.close();
        });
    server.start();
    servers.add(server);
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private OpsLegalOpsService serviceReading(String baseUrl) {
    TermsDocumentReader http = new HttpTermsDocumentReader(baseUrl);
    return new OpsLegalOpsService(
        legalOpsRepository,
        auditLogRepository,
        jobRunService,
        new StaticListableBeanFactory(Map.of("termsDocumentReader", http))
            .getBeanProvider(TermsDocumentReader.class),
        stepUpState,
        clock);
  }

  private Map<String, Object> jobRun() {
    return jdbcTemplate.queryForMap(
        "SELECT status, error_code, attempt_count FROM system_job_run WHERE job_name = ?", JOB);
  }

  private String lastResult(String code, String version) {
    return jdbcTemplate.queryForObject(
        "SELECT last_hash_check_result FROM terms_catalog WHERE terms_code = ? AND terms_version"
            + " = ?",
        String.class,
        code,
        version);
  }

  @Test
  void 게시된_원문이_등록_해시와_모두_맞으면_실행은_성공이다() throws Exception {
    String base =
        legalSource(Map.of("MARKETING/1.0", LegalSourceFixtures.MARKETING_1_0, "TOS/1.1", TOS_1_1));

    serviceReading(base).runScheduledTermsHashCheck(now);

    assertThat(jobRun()).containsEntry("status", "SUCCESS").containsEntry("error_code", null);
    assertThat(lastResult("MARKETING", "1.0")).isEqualTo("MATCH");
    assertThat(lastResult("TOS", "1.1")).isEqualTo("MATCH");
    mockMvc
        .perform(get(JOBS).param("jobName", JOB).cookie(opsSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].outcome").value("SUCCESS"));
  }

  @Test
  void 마이그레이션이_만든_카탈로그_전체를_게시_원문과_대조하면_모두_일치하고_실행은_성공이다() throws Exception {
    jdbcTemplate.update("DELETE FROM terms_catalog");
    Map<String, String> bodies = new HashMap<>();
    for (LegalCatalogFixtures.CatalogRow row : LegalCatalogFixtures.migratedCatalog()) {
      // 1.0은 시행 중, 1.1은 시행 예정으로 두어 모든 행이 매일 대조 대상이 되게 한다.
      jdbcTemplate.update(
          "INSERT INTO terms_catalog (terms_code, terms_version, title, category, required,"
              + " document_url, content_hash, effective_at) VALUES (?, ?, '약관', 'TERMS', true, ?,"
              + " ?, ?)",
          row.termsCode(),
          row.version(),
          "/legal/" + row.termsCode().toLowerCase(),
          row.contentHash(),
          Timestamp.from(
              row.version().equals("1.0")
                  ? now.minus(10, ChronoUnit.DAYS)
                  : now.plus(10, ChronoUnit.DAYS)));
      bodies.put(
          row.termsCode() + "/" + row.version(),
          LegalCatalogFixtures.source(row.termsCode(), row.version()));
    }

    serviceReading(legalSource(bodies)).runScheduledTermsHashCheck(now);

    assertThat(jobRun()).containsEntry("status", "SUCCESS").containsEntry("error_code", null);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT last_hash_check_result FROM terms_catalog", String.class))
        .hasSize(10)
        .containsOnly("MATCH");
  }

  @Test
  void 게시_뒤_본문이_바뀌면_실패와_불일치_사유를_남기고_등록_해시는_그대로_둔다() throws Exception {
    String edited = LegalSourceFixtures.MARKETING_1_0.replace("오후 9시", "오후 10시");
    String base = legalSource(Map.of("MARKETING/1.0", edited, "TOS/1.1", TOS_1_1));

    serviceReading(base).runScheduledTermsHashCheck(now);

    assertThat(jobRun())
        .containsEntry("status", "FAILED")
        .containsEntry("error_code", "TERMS_HASH_MISMATCH");
    assertThat(lastResult("MARKETING", "1.0")).isEqualTo("MISMATCH");
    assertThat(lastResult("TOS", "1.1")).isEqualTo("MATCH");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT content_hash FROM terms_catalog WHERE terms_code = 'MARKETING'",
                String.class))
        .isEqualTo(LegalSourceFixtures.MARKETING_1_0_HASH);
    mockMvc
        .perform(get(JOBS).param("jobName", JOB).cookie(opsSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].outcome").value("FAILED"))
        .andExpect(jsonPath("$.items[0].errorCode").value("TERMS_HASH_MISMATCH"));
  }

  @Test
  void 원문_주소에_연결하지_못하면_성공이_아닌_실패로_남고_같은_날_다시_실행할_수_있다() throws Exception {
    HttpServer closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    String unreachable = "http://127.0.0.1:" + closed.getAddress().getPort();
    closed.stop(0);

    serviceReading(unreachable).runScheduledTermsHashCheck(now);

    assertThat(jobRun())
        .containsEntry("status", "FAILED")
        .containsEntry("error_code", "TERMS_DOCUMENT_UNREACHABLE")
        .containsEntry("attempt_count", 1);
    assertThat(lastResult("MARKETING", "1.0")).isEqualTo("ERROR");
    mockMvc
        .perform(get(JOBS).param("jobName", JOB).cookie(opsSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].outcome").value("FAILED"));

    String base =
        legalSource(Map.of("MARKETING/1.0", LegalSourceFixtures.MARKETING_1_0, "TOS/1.1", TOS_1_1));
    serviceReading(base).runScheduledTermsHashCheck(now);

    assertThat(jobRun())
        .containsEntry("status", "SUCCESS")
        .containsEntry("error_code", null)
        .containsEntry("attempt_count", 2);
    assertThat(lastResult("MARKETING", "1.0")).isEqualTo("MATCH");
  }

  @Test
  void 원문이_게시되지_않은_약관은_오류로_기록하고_미게시_사유로_실패한다() throws Exception {
    String base = legalSource(Map.of("TOS/1.1", TOS_1_1));

    serviceReading(base).runScheduledTermsHashCheck(now);

    assertThat(jobRun())
        .containsEntry("status", "FAILED")
        .containsEntry("error_code", "TERMS_DOCUMENT_NOT_PUBLISHED");
    assertThat(lastResult("MARKETING", "1.0")).isEqualTo("ERROR");
    assertThat(lastResult("TOS", "1.1")).isEqualTo("MATCH");
  }
}
