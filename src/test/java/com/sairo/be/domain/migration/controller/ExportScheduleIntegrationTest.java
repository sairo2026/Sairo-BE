package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ExportGenerationService;
import com.sairo.be.domain.migration.service.ExportScheduleRunner;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.export.schedule-enabled=true")
class ExportScheduleIntegrationTest extends ExportIntegrationTestBase {

  private static final String URL = "/api/exports/schedule";

  @Autowired private ExportScheduleRunner runner;
  @Autowired private ExportGenerationService generationService;
  @MockitoSpyBean private InMemoryObjectStorage spiedStorage;

  private static String schedule(boolean enabled) {
    return "{\"enabled\":"
        + enabled
        + ",\"frequency\":\"MONTHLY\",\"tables\":[\"CUSTOMER\",\"PROPERTY\"]}";
  }

  private void stepUp(Cookie cookie, long seconds) {
    setSessionAttribute(
        cookie, StepUpState.STEP_UP_UNTIL_ATTRIBUTE, Instant.now().plusSeconds(seconds));
  }

  private ResultActions save(Cookie cookie, String body, Object version) throws Exception {
    return mockMvc.perform(jsonPutAs(URL, body, cookie, version));
  }

  private JsonNode current(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(URL, cookie)).andExpect(status().isOk()).andReturn());
  }

  private Cookie reserved(TestData.Staff owner) throws Exception {
    Cookie cookie = cookieOf(owner);
    stepUp(cookie, 300);
    save(cookie, schedule(true), null).andExpect(status().isOk());
    stepUp(cookie, -1);
    return cookie;
  }

  private void due() {
    jdbcTemplate.update("UPDATE export_schedule SET next_run_at = now() - interval '1 minute'");
  }

  private long onlyExport() {
    Long id = jdbcTemplate.queryForObject("SELECT id FROM export_job", Long.class);
    return id == null ? -1 : id;
  }

  private List<String> messages() {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE notification_type = 'EXPORT_SCHEDULE' ORDER BY id",
        String.class);
  }

  private List<String> actions() {
    return jdbcTemplate.queryForList(
        "SELECT action FROM export_audit_event ORDER BY id", String.class);
  }

  private ResultActions action(Cookie cookie, long id, String action) throws Exception {
    return mockMvc.perform(jsonPostAs("/api/exports/" + id + "/" + action, "", cookie));
  }

  private Cookie refreshed(TestData.Staff member) {
    return cookieOf(
        new TestData.Staff(
            member.user(),
            member.office(),
            officeMembershipRepository.findById(member.membership().getId()).orElseThrow()));
  }

  private void restrict(TestData.Staff owner, String subscription) {
    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", owner.office().getId());
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at)"
            + " VALUES (?, 'SOLO', ?, CASE WHEN ? = 'ENDED' THEN now() END)",
        owner.office().getId(),
        subscription,
        subscription);
  }

  @Test
  void 대표만_재인증하고_예약하며_끄기는_재인증_없이_된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    for (var role : List.of(OfficeMembershipRole.AGENT, OfficeMembershipRole.DEPUTY)) {
      Cookie other = cookieOf(staffIn(owner.office(), role));
      stepUp(other, 300);
      assertError(mockMvc.perform(authedGet(URL, other)), ErrorCode.FORBIDDEN);
      assertError(save(other, schedule(true), null), ErrorCode.FORBIDDEN);
    }
    JsonNode empty = current(cookie);
    assertThat(empty.get("saved").asBoolean()).isFalse();
    assertThat(empty.get("version").asLong()).isZero();
    assertThat(empty.get("lastRun").isNull()).isTrue();

    assertError(save(cookie, schedule(true), null), ErrorCode.STEP_UP_REQUIRED);
    stepUp(cookie, 300);
    for (String body :
        List.of(
            "{}",
            "{\"enabled\":true,\"frequency\":\"DAILY\",\"tables\":[\"CUSTOMER\"]}",
            "{\"enabled\":true,\"frequency\":\"MONTHLY\",\"tables\":[]}",
            "{\"enabled\":true,\"frequency\":\"MONTHLY\",\"tables\":[\"USER\"]}")) {
      assertError(save(cookie, body, null), ErrorCode.INVALID_REQUEST);
    }
    save(cookie, schedule(true), null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.tables", contains("CUSTOMER", "PROPERTY")))
        .andExpect(jsonPath("$.nextRunAt").isNotEmpty())
        .andExpect(jsonPath("$.scheduledByMembershipId").value(owner.membership().getId()))
        .andExpect(jsonPath("$.version").value(1));
    assertError(save(cookie, schedule(true), null), ErrorCode.INVALID_REQUEST);
    assertError(save(cookie, schedule(true), 7), ErrorCode.VERSION_CONFLICT);

    stepUp(cookie, -1);
    assertError(save(cookie, schedule(true), 1), ErrorCode.STEP_UP_REQUIRED);
    save(cookie, schedule(false), 1)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.stoppedReason").value("OWNER_STOPPED"))
        .andExpect(jsonPath("$.nextRunAt").isEmpty())
        .andExpect(jsonPath("$.version").value(2));
    assertThat(actions()).containsExactly("SCHEDULE_SAVED", "SCHEDULE_STOPPED");
    assertThat(runner.startDue()).isZero();
  }

  @Test
  void 만든_파일은_알림으로_알리고_받을_때_재인증하며_기록을_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    insertCustomer(owner.office().getId(), owner.membership().getId(), "합성고객");
    Cookie cookie = reserved(owner);
    assertThat(runner.startDue()).isZero();
    due();

    assertThat(runner.startDue()).isEqualTo(1);
    assertThat(runner.startDue()).isZero();
    assertThat(current(cookie).get("lastRun").get("status").asString()).isEqualTo("PENDING");
    assertThat(generationService.generatePending()).isEqualTo(1);

    long export = onlyExport();
    assertThat(unzipExport(export)).containsKeys("data/customer.csv", "data/property.csv");
    assertThat(messages())
        .singleElement()
        .asString()
        .contains("외 1개 표의 정기 내보내기 파일이 준비됐습니다", "'내보내기' 화면", "까지 받을 수 있습니다")
        .doesNotContain("합성고객", ".zip");
    assertThat(count("notification_delivery")).isZero();
    JsonNode saved = current(cookie);
    assertThat(saved.get("lastRun").get("downloadable").asBoolean()).isTrue();
    assertThat(saved.get("nextRunAt").asString()).isNotBlank();
    assertThat(saved.get("version").asLong()).isEqualTo(1);

    assertError(getExport(cookie, export), ErrorCode.STEP_UP_REQUIRED);
    stepUp(cookie, 300);
    getExport(cookie, export)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduled").value(true))
        .andExpect(jsonPath("$.downloadUrl").isNotEmpty());
    assertThat(actions())
        .containsExactly("SCHEDULE_SAVED", "SCHEDULED", "COMPLETED", "DOWNLOAD_ISSUED");

    expireExport(export);
    assertThat(current(cookie).get("lastRun").get("downloadable").asBoolean()).isFalse();
    long again = createExport(cookie, tablesBody("CUSTOMER", "PROPERTY"));
    getExport(cookie, again)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduled").value(false));
  }

  @Test
  void 이미_접수한_시각은_한_번만_기록하고_해제하면_대기_중인_정기_작업만_취소한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = reserved(owner);
    due();
    assertThat(runner.startDue()).isOne();
    long scheduled = onlyExport();
    jdbcTemplate.update(
        "UPDATE export_schedule SET next_run_at = (SELECT scheduled_for FROM export_job)");
    assertThat(runner.startDue()).isZero();
    assertThat(actions()).containsExactly("SCHEDULE_SAVED", "SCHEDULED");
    assertError(save(cookie, schedule(false), 9), ErrorCode.VERSION_CONFLICT);
    assertThat(exportStatus(scheduled)).isEqualTo("PENDING");
    long manual = createExport(cookie, tablesBody("CUSTOMER"));

    save(cookie, schedule(false), 1)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.lastRun.status").value("CANCELLED"))
        .andExpect(jsonPath("$.lastRun.retryable").value(false));
    assertThat(generationService.generatePending()).isZero();
    assertThat(exportKey(scheduled)).isNull();
    assertThat(exportKey(manual)).isNotNull();
    assertError(action(cookie, scheduled, "retry"), ErrorCode.INVALID_TRANSITION);
    assertThat(actions()).endsWith("CANCELLED", "SCHEDULE_STOPPED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT actor_membership_id FROM export_audit_event WHERE action = 'CANCELLED'",
                Long.class))
        .isEqualTo(owner.membership().getId());
  }

  @Test
  void 파일_저장_도중_예약을_해제하면_작업이_완료되지_않고_임시_파일도_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = reserved(owner);
    due();
    assertThat(runner.startDue()).isOne();
    long scheduled = onlyExport();
    AtomicReference<String> uploaded = new AtomicReference<>();
    doAnswer(
            invocation -> {
              invocation.callRealMethod();
              uploaded.set(invocation.getArgument(0, String.class));
              save(cookie, schedule(false), 1).andExpect(status().isOk());
              return null;
            })
        .when(spiedStorage)
        .put(anyString(), any(), anyString());

    generationService.generate(scheduled);

    assertThat(uploaded.get()).isNotBlank();
    assertThat(spiedStorage.find(uploaded.get())).isEmpty();
    assertThat(exportStatus(scheduled)).isEqualTo("CANCELLED");
    assertThat(exportKey(scheduled)).isNull();
    assertThat(actions())
        .containsExactly("SCHEDULE_SAVED", "SCHEDULED", "CANCELLED", "SCHEDULE_STOPPED");
    assertThat(messages()).isEmpty();
  }

  @Test
  void 정기_재시도도_대표만_받으며_직원으로_바뀐_예약자에게는_허용_표여도_보이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var successor = agentOf(owner);
    Cookie boss = reserved(owner);
    due();
    assertThat(runner.startDue()).isOne();
    long original = onlyExport();
    action(boss, original, "cancel").andExpect(status().isOk());
    long retry =
        body(action(boss, original, "retry").andExpect(status().isCreated()))
            .get("exportId")
            .asLong();
    action(boss, original, "retry")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.exportId").value(retry));
    assertThat(count("export_job")).isEqualTo(2);
    assertThat(actions()).containsOnlyOnce("RETRIED", "COMPLETED");
    assertThat(current(boss).get("lastRun").get("exportId").asLong()).isEqualTo(retry);
    assertError(getExport(boss, retry), ErrorCode.STEP_UP_REQUIRED);

    allow(owner.office().getId(), "CUSTOMER", "PROPERTY");
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'AGENT', version = version + 1 WHERE id = ?",
        owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'OWNER', version = version + 1 WHERE id = ?",
        successor.membership().getId());
    Cookie former = refreshed(owner);
    stepUp(former, 300);
    for (long id : new long[] {original, retry}) {
      assertError(getExport(former, id), ErrorCode.FORBIDDEN);
      assertError(action(former, id, "cancel"), ErrorCode.FORBIDDEN);
      assertError(action(former, id, "retry"), ErrorCode.FORBIDDEN);
    }
    mockMvc
        .perform(authedGet("/api/exports", former))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(authedGet("/api/exports/summary", former))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.lastCompletedAt").doesNotExist());
    assertThat(actions()).doesNotContain("DOWNLOAD_ISSUED");
    Cookie currentOwner = refreshed(successor);
    assertError(getExport(currentOwner, retry), ErrorCode.STEP_UP_REQUIRED);
    stepUp(currentOwner, 300);
    getExport(currentOwner, retry)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduled").value(true))
        .andExpect(jsonPath("$.downloadUrl").isNotEmpty());
    assertThat(actions()).containsOnlyOnce("DOWNLOAD_ISSUED");
  }

  @Test
  void 해제_전에_완료된_정기_파일은_재인증_뒤_만료_안에서만_받고_동시_발급은_한_번_기록한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = reserved(owner);
    due();
    assertThat(runner.startDue()).isOne();
    long export = onlyExport();
    generationService.generate(export);
    save(cookie, schedule(false), 1).andExpect(status().isOk());
    assertError(getExport(cookie, export), ErrorCode.STEP_UP_REQUIRED);
    stepUp(cookie, 300);
    jdbcTemplate.update(
        "UPDATE export_job SET created_at = now() - interval '23 hours 58 minutes',"
            + " file_expires_at = now() + interval '2 minutes' WHERE id = ?",
        export);
    CountDownLatch ready = new CountDownLatch(2);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      List<Future<JsonNode>> calls =
          List.of(1, 2).stream()
              .map(
                  n ->
                      pool.submit(
                          () -> {
                            ready.countDown();
                            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
                            return body(getExport(cookie, export).andExpect(status().isOk()));
                          }))
              .toList();
      for (Future<JsonNode> call : calls) {
        JsonNode file = call.get(60, TimeUnit.SECONDS);
        assertThat(OffsetDateTime.parse(file.get("expiresAt").asString()))
            .isEqualTo(OffsetDateTime.parse(file.get("fileExpiresAt").asString()));
        String query = URI.create(file.get("downloadUrl").asString()).getQuery();
        assertThat(Long.parseLong(query.substring(4, query.indexOf('&')))).isBetween(1L, 120L);
      }
    }
    assertThat(actions()).containsOnlyOnce("DOWNLOAD_ISSUED");
    expireExport(export);
    assertError(getExport(cookie, export), ErrorCode.EXPORT_EXPIRED);
    assertThat(generationService.purgeExpired()).isOne();
    assertThat(generationService.purgeExpired()).isZero();
    assertThat(actions()).containsOnlyOnce("FILE_DELETED");
  }

  @Test
  void 대기하다_만료된_정기_작업은_파일을_남기지_않고_재시도도_같은_권한을_확인한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = reserved(owner);
    due();
    assertThat(runner.startDue()).isOne();
    long export = onlyExport();
    expireExport(export);
    generationService.generate(export);
    assertThat(exportStatus(export)).isEqualTo("FAILED");
    assertThat(exportKey(export)).isNull();
    assertThat(actions()).endsWith("FAILED");
    restrict(owner, "PAST_DUE_RESTRICTED");
    assertError(action(cookie, export, "retry"), ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertThat(count("export_job")).isOne();
    assertThat(actions()).doesNotContain("RETRIED");
  }

  @Test
  void 두_서버가_같은_예약을_동시에_시작해도_하나만_만든다() throws Exception {
    reserved(newStaff(OfficeMembershipRole.OWNER));
    due();
    CountDownLatch ready = new CountDownLatch(2);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      List<Future<Integer>> runs =
          List.of(1, 2).stream()
              .map(
                  n ->
                      pool.submit(
                          () -> {
                            ready.countDown();
                            ready.await(30, TimeUnit.SECONDS);
                            return runner.startDue();
                          }))
              .toList();
      for (Future<Integer> run : runs) {
        run.get(60, TimeUnit.SECONDS);
      }
    }
    assertThat(count("export_job")).isEqualTo(1);
  }

  @Test
  void 대표가_바뀌면_만들지_않고_멈추며_새_대표가_다시_저장해야_한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var next = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    reserved(owner);
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'AGENT' WHERE id = ?", owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'OWNER' WHERE id = ?", next.membership().getId());
    due();

    assertThat(runner.startDue()).isZero();

    assertThat(count("export_job")).isZero();
    assertThat(messages()).singleElement().asString().contains("다시 예약해 주세요");
    Cookie cookie =
        cookieOf(
            new TestData.Staff(
                next.user(),
                next.office(),
                officeMembershipRepository.findById(next.membership().getId()).orElseThrow()));
    assertThat(current(cookie).get("stoppedReason").asString()).isEqualTo("OWNER_CHANGED");
    stepUp(cookie, 300);
    save(cookie, schedule(true), 2)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduledByMembershipId").value(next.membership().getId()));
    due();
    assertThat(runner.startDue()).isEqualTo(1);
  }

  @Test
  void 제한된_사무소는_만들지_않고_멈추며_켤_수도_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = reserved(owner);
    restrict(owner, "PAST_DUE_RESTRICTED");
    due();

    assertThat(runner.startDue()).isZero();

    assertThat(count("export_job")).isZero();
    assertThat(current(cookie).get("stoppedReason").asString()).isEqualTo("OFFICE_RESTRICTED");
    assertThat(messages()).singleElement().asString().contains("제한이 풀린 뒤");
    stepUp(cookie, 300);
    assertError(save(cookie, schedule(true), 2), ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  @Test
  void 만드는_중에_권한이_바뀌면_파일을_남기지_않고_실패를_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    reserved(owner);
    due();
    runner.startDue();
    restrict(owner, "PAST_DUE_RESTRICTED");

    generationService.generatePending();

    long export = onlyExport();
    assertThat(exportStatus(export)).isEqualTo("FAILED");
    assertThat(exportKey(export)).isNull();
    assertThat(messages()).singleElement().asString().contains("만들지 못했습니다", "다시 만들 수 있습니다");
    assertThat(actions()).endsWith("PERMISSION_REVOKED");
  }

  @Test
  void 해지된_사무소는_예약을_끄고_남은_정기_파일만_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = reserved(owner);
    due();
    runner.startDue();
    generationService.generatePending();
    long scheduled = onlyExport();
    String key = exportKey(scheduled);
    long own = createExport(cookie, tablesBody("CUSTOMER"));
    generationService.purgeExpired();
    assertThat(exportKey(scheduled)).isEqualTo(key);

    restrict(owner, "ENDED");
    assertThat(runner.stopBroken()).isEqualTo(1);
    assertThat(generationService.purgeExpired()).isEqualTo(1);

    assertThat(exportKey(scheduled)).isNull();
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(exportKey(own)).isNotNull();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT stopped_reason FROM export_schedule WHERE NOT enabled", String.class))
        .isEqualTo("OFFICE_CLOSED");
    assertThat(actions()).endsWith("SCHEDULE_STOPPED", "FILE_DELETED");
    assertThat(runner.stopBroken()).isZero();
  }
}
