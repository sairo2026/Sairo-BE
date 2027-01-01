package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository;
import com.sairo.be.domain.migration.service.ExportGenerationService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.GrantType;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ReturnGrantExportScopeIntegrationTest extends GrantTestBase {

  private static final String REVOKE =
      "UPDATE return_grant SET revoked_at = now(), revoked_reason = '회수'";
  private static final String EXPIRE =
      "UPDATE return_grant SET granted_at = now() - interval '31 days',"
          + " expires_at = now() - interval '31 days' + interval '30 days'";
  private static final String EXPIRE_SOON =
      "UPDATE return_grant SET granted_at = now() + interval '3 seconds' - interval '30 days',"
          + " expires_at = now() + interval '3 seconds' - interval '30 days' + interval '30 days'";
  private static final String GRANT_AGAIN =
      "INSERT INTO return_grant (office_id, granted_to_user_id, granted_at, expires_at) SELECT"
          + " office_id, granted_to_user_id, now(), now() + interval '30 days' FROM return_grant";

  @Autowired private ExportGenerationService generationService;
  @Autowired private PlatformTransactionManager transactions;
  @MockitoSpyBean private InMemoryObjectStorage objectStorage;
  @MockitoSpyBean private ExportJobJdbcRepository jobRepository;

  private final AtomicReference<String> uploaded = new AtomicReference<>();
  private Runnable duringUpload;

  private long closedOfficeExport() throws Exception {
    TestData.Staff owner = owner();
    TestData.Staff creator = memberIn(owner, OfficeMembershipRole.AGENT);
    TestData.Staff participant = memberIn(owner, OfficeMembershipRole.AGENT);
    mockMvc
        .perform(
            postRequest(
                    "/api/tasks/shared",
                    "{\"title\":\"직원끼리 나눈 업무\",\"dueDate\":\"2027-01-05\","
                        + "\"participantMembershipIds\":["
                        + participant.membership().getId()
                        + "]}")
                .apply(cookieOf(creator)))
        .andExpect(status().isCreated());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_share WHERE membership_id = ?",
                Long.class,
                owner.membership().getId()))
        .isZero();
    var closed =
        mockMvc
            .perform(
                postRequest(
                        "/api/offices/current/close",
                        "{\"confirmed\":true,\"archiveChoice\":\"DECLINE\"}")
                    .apply(cookieWithStepUp(owner)))
            .andExpect(status().isOk())
            .andReturn();
    long grantId = AuthFlowSupport.json(closed).get("returnGrantId").asLong();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT status FROM office_membership WHERE office_id = ?",
                String.class,
                owner.office().getId()))
        .containsExactly("REVOKED");
    Cookie grant =
        forgedGrantSession(GrantType.RETURN, grantId, owner.user().getId(), owner.office().getId());
    var created =
        mockMvc
            .perform(postRequest("/api/return-grants/" + grantId + "/export", "").apply(grant))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andReturn();
    return AuthFlowSupport.json(created).get("exportId").asLong();
  }

  private void watchUpload() {
    doAnswer(
            call -> {
              call.callRealMethod();
              uploaded.set(call.getArgument(0, String.class));
              if (duringUpload != null) {
                duringUpload.run();
              }
              return null;
            })
        .when(objectStorage)
        .put(anyString(), any(), anyString());
  }

  private String exportStatus(long exportId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM export_job WHERE id = ?", String.class, exportId);
  }

  private void assertRevoked(long exportId) {
    assertThat(exportStatus(exportId)).isEqualTo("FAILED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT file_object_key FROM export_job WHERE id = ?", String.class, exportId))
        .isNull();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT action FROM export_audit_event WHERE export_job_id = ?",
                String.class,
                exportId))
        .containsExactly("PERMISSION_REVOKED");
  }

  private String taskCsv(String key) throws IOException {
    try (ZipInputStream zip =
        new ZipInputStream(new ByteArrayInputStream(objectStorage.find(key).orElseThrow()))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        if (entry.getName().equals("data/task.csv")) {
          return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
        }
      }
    }
    throw new AssertionError("data/task.csv");
  }

  @Test
  void 사무소를_종료한_대표의_반환_파일에는_참여하지_않은_공유_업무도_들어간다() throws Exception {
    long exportId = closedOfficeExport();
    watchUpload();

    generationService.generate(exportId);

    assertThat(exportStatus(exportId)).isEqualTo("COMPLETED");
    assertThat(taskCsv(uploaded.get())).contains("직원끼리 나눈 업무");
  }

  @ParameterizedTest
  @ValueSource(strings = {REVOKE, EXPIRE})
  void 만들기_전에_반환권한이_없어지면_파일을_만들지_않는다(String end) throws Exception {
    long exportId = closedOfficeExport();
    watchUpload();
    assertThat(jdbcTemplate.update(end)).isOne();

    generationService.generate(exportId);

    assertRevoked(exportId);
    assertThat(uploaded.get()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {REVOKE, EXPIRE})
  void 올리는_동안_반환권한이_없어지면_올린_파일을_지운다(String end) throws Exception {
    long exportId = closedOfficeExport();
    duringUpload = () -> assertThat(jdbcTemplate.update(end)).isOne();
    watchUpload();

    generationService.generate(exportId);

    assertRevoked(exportId);
    assertThat(uploaded.get()).isNotBlank();
    assertThat(objectStorage.find(uploaded.get())).isEmpty();
  }

  @Test
  void 내용을_읽을_때만_반환권한이_없었으면_다시_받았어도_빠진_파일을_남기지_않는다() throws Exception {
    long exportId = closedOfficeExport();
    watchUpload();
    ExportJobJdbcRepository jobs = AopTestUtils.getUltimateTargetObject(jobRepository);
    AtomicInteger checks = new AtomicInteger();
    doAnswer(
            call -> {
              boolean snapshot = checks.incrementAndGet() == 2;
              if (snapshot) {
                elsewhere(REVOKE);
              }
              Object role = call.callRealMethod();
              if (snapshot) {
                elsewhere(GRANT_AGAIN);
              }
              return role;
            })
        .when(jobs)
        .activeRole(anyLong(), anyLong(), anyBoolean());

    generationService.generate(exportId);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM return_grant WHERE revoked_at IS NULL", Long.class))
        .isOne();
    assertRevoked(exportId);
    assertThat(uploaded.get()).isNull();
  }

  @Test
  void 마지막_확인이_기다리는_사이_반환권한이_만료되면_올린_파일을_지운다() throws Exception {
    long exportId = closedOfficeExport();
    AtomicReference<CompletableFuture<Boolean>> holder = new AtomicReference<>();
    duringUpload =
        () -> {
          assertThat(jdbcTemplate.update(EXPIRE_SOON)).isOne();
          holder.set(holdGrantUntilExpired());
        };
    watchUpload();

    generationService.generate(exportId);

    assertThat(holder.get().get(30, TimeUnit.SECONDS)).isTrue();
    assertRevoked(exportId);
    assertThat(uploaded.get()).isNotBlank();
    assertThat(objectStorage.find(uploaded.get())).isEmpty();
  }

  private void elsewhere(String sql) {
    CompletableFuture.runAsync(() -> assertThat(jdbcTemplate.update(sql)).isOne()).join();
  }

  private CompletableFuture<Boolean> holdGrantUntilExpired() {
    CountDownLatch held = new CountDownLatch(1);
    CompletableFuture<Boolean> waited =
        CompletableFuture.supplyAsync(
            () ->
                new TransactionTemplate(transactions)
                    .execute(
                        status -> {
                          jdbcTemplate.queryForList(
                              "SELECT id FROM return_grant FOR UPDATE", Long.class);
                          held.countDown();
                          return holdsUntilExpired();
                        }));
    try {
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
    return waited;
  }

  private boolean holdsUntilExpired() {
    boolean waiting = false;
    boolean expired = false;
    for (int i = 0; i < 150 && !(waiting && expired); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          waiting
              || jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND"
                      + " pg_backend_pid() = ANY (pg_blocking_pids(pid)))",
                  Boolean.class);
      expired =
          jdbcTemplate.queryForObject(
              "SELECT expires_at < clock_timestamp() - interval '100 milliseconds' FROM"
                  + " return_grant",
              Boolean.class);
    }
    return waiting && expired;
  }
}
