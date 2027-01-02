package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.migration.session-continue-enabled=true")
class ImportSessionContinueIntegrationTest extends ImportIntegrationTestBase {

  private static final String SESSIONS = "/api/import-sessions";

  @Autowired private ImportSessionRunner runner;
  @Autowired private ImportSessionRepository sessionRows;

  @Test
  void 시작하지_못하는_파일은_까닭을_남기고_건너뛰며_뒤의_파일은_계속_처리한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long changed = ready(cookie, id, "C-2,나래,,,");
    long deleted = ready(cookie, id, "C-3,다온,,,");
    long managed = ready(cookie, id, "C-4,라온,,,");
    long last = ready(cookie, id, "C-5,마루,,,");
    execute(cookie, id, first, changed, deleted, managed, last).andExpect(status().isOk());
    assertThat(view(cookie, id).get("skippedFiles")).isEmpty();

    confirmMapping(cookie, changed, CUSTOMER_MAPPING);
    jdbcTemplate.update("UPDATE import_batch SET file_deleted_at = now() WHERE id = ?", deleted);
    insertSupportRequest(owner.office().getId(), managed, "REQUESTED");
    release(busy, id);

    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(batchStatus(last)).isEqualTo("COMPLETED");
    for (long skipped : new long[] {changed, deleted, managed}) {
      assertThat(batchStatus(skipped)).isEqualTo("MAPPING");
    }
    assertThat(count("customer")).isEqualTo(2);
    JsonNode view = view(cookie, id);
    assertThat(skipped(view))
        .containsExactly(
            changed + ":FILE_CHANGED", deleted + ":FILE_DELETED", managed + ":MANAGED_BY_SUPPORT");
    assertIdle(view, "MANAGED_BY_SUPPORT", managed);

    execute(cookie, id, changed).andExpect(status().isOk());
    assertThat(batchStatus(changed)).isEqualTo("COMPLETED");
    assertThat(view(cookie, id).get("skippedFiles")).isEmpty();
    assertIdle(view(cookie, id), null, null);
  }

  @Test
  void 권한이나_쓰기가_막히면_파일을_건너뛰지_않고_전체를_멈춘다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long[] busy = fillSlots(boss);
    long id = session(member);
    long changed = ready(member, id, "C-1,가람,,,");
    long last = ready(member, id, "C-2,나래,,,");
    execute(member, id, changed, last).andExpect(status().isOk());
    confirmMapping(member, changed, CUSTOMER_MAPPING);
    allow(boss, agent, false);
    release(busy, id);

    assertIdle(view(boss, id), "PERMISSION_REVOKED", changed);
    assertThat(view(boss, id).get("skippedFiles")).isEmpty();
    assertThat(batchStatus(last)).isEqualTo("MAPPING");

    allow(boss, agent, true);
    busy = fillSlots(boss);
    execute(member, id, changed, last).andExpect(status().isOk());
    confirmMapping(member, changed, CUSTOMER_MAPPING);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        owner.office().getId());
    release(busy, id);

    assertIdle(view(boss, id), "OFFICE_WRITE_RESTRICTED", changed);
    assertThat(view(boss, id).get("skippedFiles")).isEmpty();
    assertThat(count("customer")).isZero();
  }

  @Test
  void 직접_멈추면_남은_파일을_건너뛰거나_실행하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long last = ready(cookie, id, "C-2,나래,,,");
    execute(cookie, id, first, last).andExpect(status().isOk());
    confirmMapping(cookie, first, CUSTOMER_MAPPING);
    post(cookie, id, "stop", "").andExpect(status().isOk());
    release(busy, id);

    assertIdle(view(cookie, id), "STOPPED", null);
    assertThat(view(cookie, id).get("skippedFiles")).isEmpty();
    assertThat(count("customer")).isZero();
  }

  @Test
  void 도는_중에_준비된_파일을_같은_실행에_고객부터_차례로_붙인다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long property = add(cookie, id, propertyCsv("P-1,합성상가,서울 합성로 1,,,,,"), "PROPERTY");
    confirmMapping(cookie, property, PROPERTY_MAPPING);
    long left = ready(cookie, id, "C-9,제외,,,");
    execute(cookie, id, property).andExpect(status().isOk());
    long late = ready(cookie, id, "C-1,가람,,,");
    JsonNode running = view(cookie, id);
    assertThat(running.get("canAddToRun").asBoolean()).isTrue();
    long generation = running.get("runGeneration").asLong();

    String body = addBody(generation, late);
    addToRun(cookie, id, body, "add-1").andExpect(status().isOk());
    addToRun(cookie, id, body, "add-1").andExpect(status().isOk());
    addToRun(cookie, id, body, "add-2")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RUNNING"))
        .andExpect(jsonPath("$.runGeneration").value(generation));
    assertThat(queue(id)).containsExactly(late, property);
    release(busy, id);

    assertThat(batchStatus(late)).isEqualTo("COMPLETED");
    assertThat(batchStatus(property)).isEqualTo("COMPLETED");
    assertThat(batchStatus(left)).isEqualTo("MAPPING");
    JsonNode done = view(cookie, id);
    assertIdle(done, null, null);
    assertThat(done.get("canAddToRun").asBoolean()).isFalse();
    assertError(
        addToRun(cookie, id, addBody(generation, left), null), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 차례를_기다리던_파일을_고친_뒤_다시_붙이면_고친_내용으로_한_번만_처리한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long fixed = ready(cookie, id, "C-2,나래,,,");
    execute(cookie, id, first, fixed).andExpect(status().isOk());
    confirmMapping(cookie, fixed, CUSTOMER_MAPPING);
    addToRun(cookie, id, addBody(generation(cookie, id), fixed), null).andExpect(status().isOk());
    assertThat(queue(id)).containsExactly(first, fixed);
    release(busy, id);

    assertThat(batchStatus(fixed)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(2);
    assertIdle(view(cookie, id), null, null);
  }

  @Test
  void 건너뛴_파일을_같은_실행에_다시_붙이면_건너뛴_목록에서_빠진다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long changed = ready(cookie, id, "C-1,가람,,,");
    long last = ready(cookie, id, "C-2,나래,,,");
    execute(cookie, id, changed, last).andExpect(status().isOk());
    jdbcTemplate.update(
        "UPDATE import_session SET run_position = 1, run_skipped_batch_ids = ARRAY[?::bigint],"
            + " run_skip_reasons = ARRAY['FILE_CHANGED'], run_skip_generation = run_generation"
            + " WHERE id = ?",
        changed,
        id);
    assertThat(skipped(view(cookie, id))).containsExactly(changed + ":FILE_CHANGED");

    addToRun(cookie, id, addBody(generation(cookie, id), changed), null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.skippedFiles").isEmpty());
    release(busy, id);

    assertThat(batchStatus(changed)).isEqualTo("COMPLETED");
    assertThat(batchStatus(last)).isEqualTo("COMPLETED");
    assertIdle(view(cookie, id), null, null);
  }

  @Test
  void 다른_실행이나_다른_사람이나_바뀐_파일이면_아무것도_붙이지_않는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie stranger = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    fillSlots(boss);
    long id = session(member);
    long first = ready(member, id, "C-1,가람,,,");
    execute(member, id, first).andExpect(status().isOk());
    long late = ready(member, id, "C-2,나래,,,");
    long unmapped = add(member, id, customerCsv("C-3,다온,,,"), "CUSTOMER");
    long generation = generation(member, id);

    assertThat(view(boss, id).get("canAddToRun").asBoolean()).isFalse();
    assertError(addToRun(boss, id, addBody(generation, late), null), ErrorCode.FORBIDDEN);
    assertError(
        addToRun(stranger, id, addBody(generation, late), null), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        addToRun(member, id, addBody(generation - 1, late), null), ErrorCode.VERSION_CONFLICT);
    assertError(
        addToRun(member, id, "{\"files\":[{\"batchId\":1,\"version\":1}]}", null),
        ErrorCode.INVALID_REQUEST);
    assertError(
            addToRun(member, id, addBody(generation, late, unmapped), null),
            ErrorCode.INVALID_TRANSITION)
        .andExpect(jsonPath("$.changedFiles[0].batchId").value(unmapped));
    assertThat(queue(id)).containsExactly(first);
  }

  @Test
  void 예전_서버가_다시_실행하면_지난_실행에서_건너뛴_기록을_보이지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long[] busy = fillSlots(cookie);
    long id = session(cookie);
    long changed = ready(cookie, id, "C-1,가람,,,");
    execute(cookie, id, changed).andExpect(status().isOk());
    confirmMapping(cookie, changed, CUSTOMER_MAPPING);
    release(busy, id);
    assertThat(skipped(view(cookie, id))).containsExactly(changed + ":FILE_CHANGED");

    jdbcTemplate.update(
        "UPDATE import_session SET run_generation = run_generation + 1 WHERE id = ?", id);

    assertThat(view(cookie, id).get("skippedFiles")).isEmpty();
  }

  private List<Long> queue(long sessionId) {
    return jdbcTemplate.queryForList(
        "SELECT f.batch_id FROM import_session s, unnest(s.run_batch_ids) WITH ORDINALITY"
            + " f(batch_id, place) WHERE s.id = ? AND f.place > s.run_position ORDER BY f.place",
        Long.class,
        sessionId);
  }

  private static List<String> skipped(JsonNode view) {
    List<String> files = new ArrayList<>();
    view.get("skippedFiles")
        .forEach(
            file -> files.add(file.get("batchId").asLong() + ":" + file.get("reason").asString()));
    return files;
  }

  private long contract(Cookie cookie, long sessionId) throws Exception {
    long batchId =
        add(
            cookie,
            sessionId,
            csvWith("계약번호,매물번호,거래유형,계약일,매매가(만원),매도인,매수인", "K-1,없음,매매,2026-01-05,100,합성주,합성인"),
            "CONTRACT");
    confirmMapping(
        cookie,
        batchId,
        """
        {"sourceSystem":"합성","mappings":[
          {"sourceColumn":"계약번호","targetField":"contractSourceId"},
          {"sourceColumn":"매물번호","targetField":"contractPropertySourceId"},
          {"sourceColumn":"거래유형","targetField":"contractDealType"},
          {"sourceColumn":"계약일","targetField":"contractSignedDate"},
          {"sourceColumn":"매매가(만원)","targetField":"contractSalePrice"},
          {"sourceColumn":"매도인","targetField":"contractSellerName"},
          {"sourceColumn":"매수인","targetField":"contractBuyerName"}]}
        """);
    return batchId;
  }

  private static List<String> waiting(JsonNode view) {
    List<String> files = new ArrayList<>();
    view.get("waitingFiles")
        .forEach(
            file ->
                files.add(
                    (file.get("batchId").isNull()
                            ? "upload " + file.get("uploadId").asLong()
                            : "file " + file.get("batchId").asLong())
                        + ":"
                        + file.get("reason").asString()));
    return files;
  }

  private boolean polled(long sessionId, boolean waits) {
    return sessionRows
        .runningIdle(20, waits ? Instant.now().minus(Duration.ofHours(24)) : null)
        .contains(sessionId);
  }

  @Test
  void 계약은_같은_묶음의_고객과_매물이_끝날_때까지_기다렸다가_저절로_이어진다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long first = ready(cookie, id, "C-1,가람,,,");
    long late = add(cookie, id, customerCsv("C-2,나래,,,"), "CUSTOMER");
    long property = add(cookie, id, propertyCsv("P-1,합성상가,서울 합성로 1,,,,,"), "PROPERTY");
    long contract = contract(cookie, id);
    execute(cookie, id, contract, first).andExpect(status().isOk());
    runner.advanceAll(List.of(id));

    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(batchStatus(contract)).isEqualTo("MAPPING");
    JsonNode waiting = view(cookie, id);
    assertThat(waiting.get("status").asString()).isEqualTo("RUNNING");
    assertThat(waiting(waiting))
        .containsExactly("file " + late + ":NOT_STARTED", "file " + property + ":NOT_STARTED");
    assertThat(polled(id, true)).isFalse();
    assertThat(polled(id, false)).isTrue();

    confirmMapping(cookie, late, CUSTOMER_MAPPING);
    addToRun(cookie, id, addBody(generation(cookie, id), late), null).andExpect(status().isOk());
    runner.advanceAll(List.of(id));
    assertThat(batchStatus(late)).isEqualTo("COMPLETED");
    assertThat(batchStatus(contract)).isEqualTo("MAPPING");
    assertThat(waiting(view(cookie, id))).containsExactly("file " + property + ":NOT_STARTED");

    mockMvc
        .perform(deleteAs(SESSIONS + "/" + id + "/files/" + property, cookie))
        .andExpect(status().is2xxSuccessful());
    runner.advanceAll(List.of(id));
    assertThat(batchStatus(contract)).isEqualTo("FAILED");
    JsonNode done = view(cookie, id);
    assertIdle(done, null, null);
    assertThat(waiting(done)).isEmpty();
  }

  @Test
  void 나누는_중인_파일도_기다리고_하루가_지나면_까닭을_남기고_멈춘다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = session(cookie);
    long contract = contract(cookie, id);
    Long upload =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_upload (office_id, session_id, membership_id, target_type,"
                + " file_name, file_size, file_sha256, part_bytes, part_count, status,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'CUSTOMER', '합성.csv', 10,"
                + " repeat('0', 64), 10, 1, 'SPLITTING', now(), now())"
                + " RETURNING id",
            Long.class,
            owner.office().getId(),
            id,
            owner.membership().getId());
    execute(cookie, id, contract).andExpect(status().isOk());
    runner.advanceAll(List.of(id));
    assertThat(waiting(view(cookie, id))).containsExactly("upload " + upload + ":SPLITTING");

    jdbcTemplate.update(
        "UPDATE import_session SET updated_at = now() - interval '25 hours' WHERE id = ?", id);
    assertThat(polled(id, true)).isTrue();
    runner.advanceAll(List.of(id));
    assertThat(batchStatus(contract)).isEqualTo("MAPPING");
    assertIdle(view(cookie, id), "EARLIER_FILES_UNFINISHED", contract);

    jdbcTemplate.update("UPDATE import_upload SET status = 'CANCELLED' WHERE id = ?", upload);
    execute(cookie, id, contract).andExpect(status().isOk());
    runner.advanceAll(List.of(id));
    assertThat(batchStatus(contract)).isEqualTo("FAILED");
  }

  private void allow(Cookie boss, TestData.Staff staff, boolean allowed) throws Exception {
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + staff.membership().getId(),
                "{\"allowed\":" + allowed + "}",
                boss,
                null))
        .andExpect(status().isOk());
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

  private long add(Cookie cookie, long sessionId, byte[] content, String type) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    multipart("/api/import-batches")
                        .file(
                            new MockMultipartFile(
                                "file", "자료.csv", "application/octet-stream", content))
                        .param("targetType", type)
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
    long batchId = add(cookie, sessionId, customerCsv(rows), "CUSTOMER");
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    return batchId;
  }

  private ResultActions execute(Cookie cookie, long sessionId, long... files) throws Exception {
    return post(cookie, sessionId, "execute", sessionFiles(files));
  }

  private ResultActions post(Cookie cookie, long sessionId, String action, String body)
      throws Exception {
    return mockMvc.perform(jsonPostAs(SESSIONS + "/" + sessionId + "/" + action, body, cookie));
  }

  private ResultActions addToRun(Cookie cookie, long sessionId, String body, String key)
      throws Exception {
    var request = jsonPostAs(SESSIONS + "/" + sessionId + "/run-files", body, cookie);
    return mockMvc.perform(key == null ? request : request.header("Idempotency-Key", key));
  }

  private String addBody(long generation, long... files) {
    return "{\"runGeneration\":" + generation + "," + sessionFiles(files).substring(1);
  }

  private long generation(Cookie cookie, long sessionId) throws Exception {
    return view(cookie, sessionId).get("runGeneration").asLong();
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
    } else {
      assertThat(view.get("stoppedReason").asString()).isEqualTo(reason);
    }
    if (batchId == null) {
      assertThat(view.get("stoppedBatchId").isNull()).isTrue();
    } else {
      assertThat(view.get("stoppedBatchId").longValue()).isEqualTo(batchId);
    }
  }
}
