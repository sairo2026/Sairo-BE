package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.service.ImportSessionRunner;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportSessionTargetIntegrationTest extends ImportIntegrationTestBase {

  private static final String SESSIONS = "/api/import-sessions";

  @Autowired private ImportSessionRunner runner;
  @MockitoSpyBean private ImportSessionRepository sessions;

  @Test
  void 이전_실패는_재시작하거나_다음으로_넘어간_실행을_멈추지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long id = session(cookie);
    long batch = ready(cookie, id, "C-1,가상고객,,,");
    long office = owner.office().getId();
    long member = owner.membership().getId();
    Instant now = Instant.now();
    var targets = List.of(new ImportSessionRepository.Target(batch, 1L, true));
    sessions.start(id, ImportSessionRepository.EXECUTE, member, null, targets, now);
    var first = sessions.find(office, id, false).orElseThrow();
    sessions.stop(first, null, null, now);
    sessions.start(id, ImportSessionRepository.EXECUTE, member, null, targets, now);
    var second = sessions.find(office, id, false).orElseThrow();
    assertThat(second.runGeneration()).isGreaterThan(first.runGeneration());
    sessions.stop(first, "FILE_CHANGED", batch, now);
    sessions.advance(first);
    assertThat(sessions.find(office, id, false).orElseThrow().running()).isTrue();
    assertThat(sessions.find(office, id, false).orElseThrow().runPosition()).isZero();
    sessions.advance(second);
    sessions.stop(second, "FILE_CHANGED", batch, now);
    var advanced = sessions.find(office, id, false).orElseThrow();
    assertThat(advanced.running()).isTrue();
    sessions.stop(advanced, "FILE_CHANGED", batch, now);
    assertThat(sessions.find(office, id, false).orElseThrow().running()).isFalse();
  }

  @Test
  void 앞_실행의_실패를_적기_직전에_다른_탭이_다시_시작해도_새_실행은_끝까지_간다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] first = fillSlots(cookie);
    long id = session(cookie);
    long changed = ready(cookie, id, "C-1,가람,,,");
    long chosen = ready(cookie, id, "C-2,나래,,,");
    run(cookie, id, "execute", sessionFiles(changed)).andExpect(status().isOk());
    confirmMapping(cookie, changed, CUSTOMER_MAPPING);
    List<long[]> second = new ArrayList<>();
    ImportSessionRepository target = AopTestUtils.getUltimateTargetObject(sessions);
    doAnswer(
            failure -> {
              if (second.isEmpty()) {
                CompletableFuture.runAsync(
                        () -> {
                          try {
                            second.add(fillSlots(cookie));
                            run(cookie, id, "stop", "").andExpect(status().isOk());
                            run(cookie, id, "execute", sessionFiles(chosen))
                                .andExpect(status().isOk());
                          } catch (Exception exception) {
                            throw new IllegalStateException(exception);
                          }
                        })
                    .get(30, TimeUnit.SECONDS);
              }
              return failure.callRealMethod();
            })
        .when(target)
        .stop(any(), eq("FILE_CHANGED"), eq(changed), any());

    release(first, id);

    assertThat(second).hasSize(1);
    JsonNode running = view(cookie, id);
    assertThat(running.get("status").asString()).isEqualTo("RUNNING");
    assertThat(running.get("stoppedReason").isNull()).isTrue();
    release(second.getFirst(), id);
    assertThat(batchStatus(changed)).isEqualTo("MAPPING");
    assertThat(batchStatus(chosen)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(1);
    assertIdle(view(cookie, id), null, null);
  }

  @Test
  void 목록이_없거나_비었거나_파일을_찾지_못하는_실행_중_묶음은_완료로_보지_않고_멈춘다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String constraint =
        jdbcTemplate.queryForObject(
            "SELECT conname FROM pg_constraint WHERE conrelid = 'public.import_session'::regclass"
                + " AND contype = 'c' AND pg_get_constraintdef(oid) LIKE '%cardinality%'",
            String.class);
    String definition =
        jdbcTemplate.queryForObject(
            "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
            String.class,
            constraint);
    jdbcTemplate.execute("ALTER TABLE import_session DROP CONSTRAINT " + constraint);
    try {
      for (String list : List.of("NULL", "'{}'", "'{999999999}'")) {
        long[] busy = fillSlots(cookie);
        long id = session(cookie);
        long file = ready(cookie, id, "C-1,가람,,,");
        run(cookie, id, "execute", sessionFiles(file)).andExpect(status().isOk());
        jdbcTemplate.update(
            "UPDATE import_session SET run_batch_ids = "
                + list
                + ", run_batch_versions = "
                + list
                + " WHERE id = ?",
            id);

        release(busy, id);

        JsonNode view = view(cookie, id);
        assertThat(view.get("status").asString()).isEqualTo("IDLE");
        assertThat(view.get("stoppedReason").asString()).isEqualTo("CANNOT_START");
        assertThat(view.get("stoppedBatchId").isNull()).isTrue();
        assertThat(batchStatus(file)).isEqualTo("MAPPING");
      }
    } finally {
      jdbcTemplate.update("UPDATE import_session SET status = 'IDLE'");
      jdbcTemplate.execute(
          "ALTER TABLE import_session ADD CONSTRAINT " + constraint + " " + definition);
    }
    assertThat(count("customer")).isZero();
  }

  private long session(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(SESSIONS, "{}", cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("sessionId")
        .longValue();
  }

  private long add(Cookie cookie, long sessionId, String... rows) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    multipart("/api/import-batches")
                        .file(
                            new MockMultipartFile(
                                "file", "자료.csv", "application/octet-stream", customerCsv(rows)))
                        .param("targetType", "CUSTOMER")
                        .param("sessionId", String.valueOf(sessionId))
                        .cookie(cookie)
                        .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .andExpect(status().isOk())
                .andReturn())
        .get("batchId")
        .longValue();
  }

  private long ready(Cookie cookie, long sessionId, String... rows) throws Exception {
    long batchId = add(cookie, sessionId, rows);
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    return batchId;
  }

  private ResultActions run(Cookie cookie, long sessionId, String action, String body)
      throws Exception {
    return mockMvc.perform(jsonPostAs(SESSIONS + "/" + sessionId + "/" + action, body, cookie));
  }

  private ResultActions run(Cookie cookie, long sessionId, String action, String body, String key)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(SESSIONS + "/" + sessionId + "/" + action, body, cookie)
            .header("Idempotency-Key", key));
  }

  private JsonNode view(Cookie cookie, long sessionId) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet(SESSIONS + "/" + sessionId, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private long[] fillSlots(Cookie cookie) throws Exception {
    long[] busy = {
      readyCustomerBatch(cookie, "Z-1,가득,,,"), readyCustomerBatch(cookie, "Z-2,가득둘,,,")
    };
    forceStatus(busy[0], "EXECUTING");
    forceStatus(busy[1], "EXECUTING");
    return busy;
  }

  private void release(long[] busy, long sessionId) {
    forceStatus(busy[0], "CANCELLED");
    forceStatus(busy[1], "CANCELLED");
    runner.advanceAll(List.of(sessionId));
  }

  private void assertIdle(JsonNode view, String reason, Long batchId) {
    assertThat(view.get("status").asString()).isEqualTo("IDLE");
    if (reason == null) {
      assertThat(view.get("stoppedReason").isNull()).isTrue();
      assertThat(view.get("stoppedBatchId").isNull()).isTrue();
    } else {
      assertThat(view.get("stoppedReason").asString()).isEqualTo(reason);
      assertThat(view.get("stoppedBatchId").longValue()).isEqualTo(batchId);
    }
  }

  @Test
  void 실행_중에_열_연결을_마친_파일은_확인한_목록에_없으면_실행하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long chosen = ready(cookie, id, "C-1,가람,,,");
    long left = add(cookie, id, "C-2,나래,,,");
    long excluded = ready(cookie, id, "C-3,다온,,,");
    run(cookie, id, "execute", sessionFiles(chosen))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RUNNING"));

    confirmMapping(cookie, left, CUSTOMER_MAPPING);
    release(busy, id);

    assertThat(batchStatus(chosen)).isEqualTo("COMPLETED");
    assertThat(batchStatus(left)).isEqualTo("MAPPING");
    assertThat(batchStatus(excluded)).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(1);
    assertIdle(view(cookie, id), null, null);

    run(cookie, id, "execute", sessionFiles(excluded)).andExpect(status().isOk());
    assertThat(batchStatus(excluded)).isEqualTo("COMPLETED");
    assertThat(batchStatus(left)).isEqualTo("MAPPING");
  }

  @Test
  void 확인한_뒤_다른_직원이_바꾼_파일은_저장하지_않고_이유를_남긴다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long[] busy = fillSlots(boss);
    long id = session(member);
    long first = ready(member, id, "C-1,가람,,,");
    long changed = ready(member, id, "C-2,나래,,,");
    long last = ready(member, id, "C-3,다온,,,");
    run(member, id, "execute", sessionFiles(first, changed, last)).andExpect(status().isOk());

    confirmMapping(boss, changed, CUSTOMER_MAPPING);
    release(busy, id);

    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(batchStatus(changed)).isEqualTo("MAPPING");
    assertThat(batchStatus(last)).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(1);
    assertIdle(view(member, id), "FILE_CHANGED", changed);

    run(member, id, "execute", sessionFiles(changed)).andExpect(status().isOk());
    assertThat(batchStatus(changed)).isEqualTo("COMPLETED");
    assertThat(batchStatus(last)).isEqualTo("MAPPING");
    assertIdle(view(member, id), null, null);
  }

  @Test
  void 실행_중에_시트를_바꾸거나_묶음에서_뺀_파일도_조용히_건너뛰지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long removed = ready(cookie, id, "C-1,가람,,,");
    long last = ready(cookie, id, "C-2,나래,,,");
    long[] busy = fillSlots(cookie);
    run(cookie, id, "execute", sessionFiles(removed, last)).andExpect(status().isOk());

    mockMvc
        .perform(deleteAs(SESSIONS + "/" + id + "/files/" + removed, cookie))
        .andExpect(status().isNoContent());
    release(busy, id);

    assertThat(batchStatus(removed)).isEqualTo("MAPPING");
    assertThat(batchStatus(last)).isEqualTo("MAPPING");
    assertThat(count("customer")).isZero();
    assertIdle(view(cookie, id), "FILE_CHANGED", removed);
  }

  @Test
  void 동시에_다른_목록으로_두_번_실행하면_하나만_받고_그_목록만_실행한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    List<Long> files = List.of(ready(cookie, id, "C-1,가람,,,"), ready(cookie, id, "C-2,나래,,,"));
    List<String> bodies = List.of(sessionFiles(files.get(0)), sessionFiles(files.get(1)));
    CyclicBarrier start = new CyclicBarrier(2);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<Integer> statuses = new ArrayList<>();
    try {
      List<Future<Integer>> responses = new ArrayList<>();
      for (String body : bodies) {
        responses.add(
            pool.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  return run(cookie, id, "execute", body).andReturn().getResponse().getStatus();
                }));
      }
      for (Future<Integer> response : responses) {
        statuses.add(response.get(30, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(statuses).containsExactlyInAnyOrder(200, 409);
    int winner = statuses.indexOf(200);

    release(busy, id);

    assertThat(batchStatus(files.get(winner))).isEqualTo("COMPLETED");
    assertThat(batchStatus(files.get(1 - winner))).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 멈춘_뒤_다시_실행해도_새로_확인한_목록만_실행한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long second = ready(cookie, id, "C-2,나래,,,");
    run(cookie, id, "execute", sessionFiles(first, second)).andExpect(status().isOk());
    run(cookie, id, "stop", "").andExpect(status().isOk());

    run(cookie, id, "execute", sessionFiles(second)).andExpect(status().isOk());
    release(busy, id);

    assertThat(batchStatus(first)).isEqualTo("MAPPING");
    assertThat(batchStatus(second)).isEqualTo("COMPLETED");
    assertIdle(view(cookie, id), null, null);
  }

  @Test
  void 목록이_없거나_비었거나_겹치면_받지_않고_이_묶음의_파일이_아니면_똑같이_없다고_답한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie stranger = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long file = ready(cookie, id, "C-1,가람,,,");
    long other = ready(cookie, session(cookie), "C-2,나래,,,");
    long foreign = ready(stranger, session(stranger), "C-3,다온,,,");
    String target = "{\"batchId\":" + file + ",\"version\":" + batchVersion(file) + "}";

    for (String action : List.of("execute", "retry-failed")) {
      for (String body :
          List.of(
              "",
              "{}",
              "{\"files\":null}",
              "{\"files\":[]}",
              "{\"files\":[null]}",
              "{\"files\":[{\"batchId\":" + file + "}]}",
              "{\"files\":[{\"version\":1}]}",
              "{\"files\":[{\"batchId\":0,\"version\":1}]}",
              "{\"files\":[" + target + "," + target + "]}")) {
        assertError(run(cookie, id, action, body), ErrorCode.INVALID_REQUEST)
            .andExpect(jsonPath("$.fieldErrors.length()").value(1));
      }
      for (String body :
          List.of(
              sessionFiles(file, other),
              sessionFiles(file, foreign),
              "{\"files\":[" + target + ",{\"batchId\":999999999,\"version\":1}]}")) {
        assertError(run(cookie, id, action, body), ErrorCode.RESOURCE_NOT_FOUND)
            .andExpect(jsonPath("$.changedFiles").doesNotExist());
      }
    }
    assertThat(batchStatus(file)).isEqualTo("MAPPING");
    assertThat(count("customer")).isZero();
  }

  @Test
  void 하나라도_바뀌었거나_실행할_수_없으면_아무것도_실행하지_않고_어느_파일인지_알려_준다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long same = ready(cookie, id, "C-1,가람,,,");
    long changed = ready(cookie, id, "C-2,나래,,,");
    long waiting = add(cookie, id, "C-3,다온,,,");
    String confirmed = sessionFiles(same, changed);
    confirmMapping(cookie, changed, CUSTOMER_MAPPING);

    assertError(run(cookie, id, "execute", confirmed), ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.changedFiles.length()").value(1))
        .andExpect(jsonPath("$.changedFiles[0].batchId").value(changed))
        .andExpect(jsonPath("$.changedFiles[0].reason").value("VERSION_CHANGED"));
    assertError(
            run(cookie, id, "execute", sessionFiles(same, waiting)), ErrorCode.INVALID_TRANSITION)
        .andExpect(jsonPath("$.changedFiles.length()").value(1))
        .andExpect(jsonPath("$.changedFiles[0].batchId").value(waiting))
        .andExpect(jsonPath("$.changedFiles[0].reason").value("NOT_RUNNABLE"));
    assertError(run(cookie, id, "retry-failed", sessionFiles(same)), ErrorCode.INVALID_TRANSITION)
        .andExpect(jsonPath("$.changedFiles[0].batchId").value(same));

    assertThat(count("customer")).isZero();
    assertIdle(view(cookie, id), null, null);
  }

  @Test
  void 같은_키로_다른_목록을_보내면_받지_않고_순서만_다른_같은_목록은_같은_요청으로_본다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long second = ready(cookie, id, "C-2,나래,,,");
    long third = ready(cookie, id, "C-3,다온,,,");
    String confirmed = sessionFiles(first, second);
    String reversed = sessionFiles(second, first);
    String different = sessionFiles(first, third);
    run(cookie, id, "execute", confirmed, "run-1").andExpect(status().isOk());

    assertError(run(cookie, id, "execute", different, "run-1"), ErrorCode.INVALID_REQUEST)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));
    run(cookie, id, "execute", reversed, "run-1").andExpect(status().isOk());

    assertThat(batchStatus(third)).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(2);
  }

  @Test
  void 다시_처리도_고른_파일만_하고_줄을_고친_뒤의_옛_버전은_받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,,,,");
    long second = ready(cookie, id, "C-2,,,,");
    run(cookie, id, "execute", sessionFiles(first, second)).andExpect(status().isOk());
    fix(cookie, second);
    long before = batchVersion(first);
    String confirmed = sessionFiles(first);
    String updatedAt = updatedAt(first);
    fix(cookie, first);

    assertThat(batchVersion(first)).isGreaterThan(before);
    assertThat(updatedAt(first)).isEqualTo(updatedAt);
    assertError(run(cookie, id, "retry-failed", confirmed), ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.changedFiles[0].batchId").value(first));
    assertThat(count("customer")).isZero();

    run(cookie, id, "retry-failed", sessionFiles(first)).andExpect(status().isOk());
    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(batchStatus(second)).isEqualTo("FAILED");
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 다시_처리를_기다리는_동안_줄을_고치면_저장하지_않고_이유를_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long file = ready(cookie, id, "C-1,,,,");
    run(cookie, id, "execute", sessionFiles(file)).andExpect(status().isOk());
    long[] busy = fillSlots(cookie);
    run(cookie, id, "retry-failed", sessionFiles(file))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RUNNING"));

    fix(cookie, file);
    release(busy, id);

    assertThat(batchStatus(file)).isEqualTo("FAILED");
    assertThat(count("customer")).isZero();
    assertIdle(view(cookie, id), "FILE_CHANGED", file);
  }

  @Test
  void 파일_하나의_다시_처리는_줄을_고치기_전_버전도_지금처럼_받는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyCustomerBatch(cookie, "C-1,,,,");
    long mapped = batchVersion(batch);
    executeBatch(cookie, batch);
    long seen = batchVersion(batch);
    fix(cookie, batch);
    fix(cookie, batch);
    String url = "/api/import-batches/" + batch + "/retry-failed";

    assertError(
        mockMvc.perform(jsonPostAsWithVersion(url, cookie, mapped)), ErrorCode.VERSION_CONFLICT);
    mockMvc.perform(jsonPostAsWithVersion(url, cookie, seen)).andExpect(status().isOk());

    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertError(
        mockMvc.perform(
            jsonPostAsWithVersion("/api/import-batches/" + batch + "/cancel", cookie, seen)),
        ErrorCode.VERSION_CONFLICT);
  }

  private MockHttpServletRequestBuilder jsonPostAsWithVersion(
      String url, Cookie cookie, long version) {
    return jsonPostAs(url, "", cookie).header("If-Match", String.valueOf(version));
  }

  private void fix(Cookie cookie, long batchId) throws Exception {
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-batches/" + batchId + "/rows/2/correction",
                "{\"values\":{\"customerName\":\"고침\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
  }

  private String updatedAt(long batchId) {
    return jdbcTemplate.queryForObject(
        "SELECT updated_at::text FROM import_batch WHERE id = ?", String.class, batchId);
  }

  private long generation(long sessionId) {
    return jdbcTemplate.queryForObject(
        "SELECT run_generation FROM import_session WHERE id = ?", Long.class, sessionId);
  }

  private static String ofRun(long generation) {
    return "{\"runGeneration\":" + generation + "}";
  }

  @Test
  void 앞_실행을_멈추려던_요청이_늦게_와도_새_실행은_멈추지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    fillSlots(cookie);
    long id = session(cookie);
    long file = ready(cookie, id, "C-1,가람,,,");
    run(cookie, id, "execute", sessionFiles(file)).andExpect(status().isOk());
    long first = generation(id);
    run(cookie, id, "stop", ofRun(first)).andExpect(status().isOk());
    run(cookie, id, "execute", sessionFiles(file))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.runGeneration").value(first + 1));

    assertError(run(cookie, id, "stop", ofRun(first)), ErrorCode.VERSION_CONFLICT);

    JsonNode running = view(cookie, id);
    assertThat(running.get("status").asString()).isEqualTo("RUNNING");
    assertThat(running.get("runGeneration").longValue()).isEqualTo(first + 1);
    run(cookie, id, "stop", ofRun(first + 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.stoppedReason").value("STOPPED"));
    assertError(run(cookie, id, "stop", ofRun(first + 1)), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 실행_번호가_없는_멈춤_요청은_다시_시작한_직후에만_받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    fillSlots(cookie);
    long id = session(cookie);
    long file = ready(cookie, id, "C-1,가람,,,");
    run(cookie, id, "execute", sessionFiles(file)).andExpect(status().isOk());
    run(cookie, id, "stop", "").andExpect(status().isOk());
    run(cookie, id, "execute", sessionFiles(file)).andExpect(status().isOk());

    assertError(run(cookie, id, "stop", ""), ErrorCode.VERSION_CONFLICT);
    assertError(run(cookie, id, "stop", "{}"), ErrorCode.VERSION_CONFLICT);
    assertThat(view(cookie, id).get("status").asString()).isEqualTo("RUNNING");

    jdbcTemplate.update(
        "UPDATE import_session SET run_requested_at = now() - interval '11 seconds' WHERE id = ?",
        id);
    mockMvc
        .perform(
            post(SESSIONS + "/" + id + "/stop")
                .cookie(cookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isOk());
    assertThat(view(cookie, id).get("status").asString()).isEqualTo("IDLE");
  }

  private void loseFile(long batchId) {
    objectStorage.delete(
        jdbcTemplate.queryForObject(
            "SELECT file_object_key FROM import_batch WHERE id = ?", String.class, batchId));
  }

  @Test
  void 마지막_파일을_읽지_못해_멈추면_묶음에_이유와_파일을_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long last = ready(cookie, id, "C-2,나래,,,");
    loseFile(last);

    run(cookie, id, "execute", sessionFiles(first, last)).andExpect(status().isOk());
    runner.advanceAll(List.of(id));

    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(batchStatus(last)).isEqualTo("FAILED");
    assertIdle(view(cookie, id), "INTERRUPTED", last);
  }

  @Test
  void 가운데_파일이_멈추고_나머지가_끝나도_멈춘_파일을_묶음에_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long last = ready(cookie, id, "C-2,나래,,,");
    loseFile(first);

    run(cookie, id, "execute", sessionFiles(first, last)).andExpect(status().isOk());
    runner.advanceAll(List.of(id));

    assertThat(batchStatus(first)).isEqualTo("FAILED");
    assertThat(batchStatus(last)).isEqualTo("COMPLETED");
    assertIdle(view(cookie, id), "INTERRUPTED", first);
  }

  @Test
  void 마지막_파일이_멈춘_이유를_구분하고_줄만_실패했으면_멈췄다고_하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long file = ready(cookie, id, "C-1,,,,");
    run(cookie, id, "execute", sessionFiles(file)).andExpect(status().isOk());
    runner.advanceAll(List.of(id));
    assertThat(batchStatus(file)).isEqualTo("FAILED");
    assertIdle(view(cookie, id), null, null);

    Map<String, String> reasons =
        Map.of(
            "가져오기 권한이 없어 멈췄습니다. 저장한 줄은 그대로 있습니다.", "PERMISSION_REVOKED",
            "사무소가 읽기만 가능한 상태라 멈췄습니다. 저장한 줄은 그대로 있습니다.", "OFFICE_WRITE_RESTRICTED",
            "필수 동의가 없어 멈췄습니다. 저장한 줄은 그대로 있습니다.", "SUBPROCESSING_CONSENT_REQUIRED",
            "실행을 멈췄습니다. 저장한 줄은 그대로 있습니다.", "STOPPED",
            "실행 중 오류가 발생해 일부 줄을 처리하지 못했습니다.", "INTERRUPTED");
    for (Map.Entry<String, String> reason : reasons.entrySet()) {
      jdbcTemplate.update(
          "UPDATE import_batch SET failure_reason = ? WHERE id = ?", reason.getKey(), file);
      jdbcTemplate.update("UPDATE import_session SET status = 'RUNNING' WHERE id = ?", id);

      runner.advanceAll(List.of(id));

      assertIdle(view(cookie, id), reason.getValue(), file);
    }
  }
}
