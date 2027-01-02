package com.sairo.be.domain.migration.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.NewJob;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.VersionedId;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.property-activation.enabled=true",
      "sairo.property-activation.part-size=3"
    })
class PropertyActivationIntegrationTest extends ImportIntegrationTestBase {

  private static final String URL = "/api/property-activations";
  private static final String SESSIONS = "/api/import-sessions";

  private static final class Crash extends Error {
    private Crash() {
      super("합성 중단", null, false, false);
    }
  }

  @MockitoSpyBean private BulkJobProcessor processor;
  @MockitoSpyBean private ImportWriteGate gate;
  @Autowired private BulkJobRepository jobs;
  @Autowired private PropertyActivationRunner runner;
  @Autowired private StaffWorkPoller poller;
  @Autowired private BulkJobPurger purger;

  private JsonNode json(Cookie cookie, String url) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
  }

  private JsonNode sent(Cookie cookie, String url, String body, int code) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(jsonPostAs(url, body, cookie)).andExpect(status().is(code)).andReturn());
  }

  private JsonNode run(Cookie cookie, long id) throws Exception {
    return json(cookie, URL + "/" + id);
  }

  private long start(Cookie cookie, String scope) throws Exception {
    return sent(cookie, URL, body(scope, ""), 201).get("activationId").longValue();
  }

  private static String body(String scope, String rest) {
    return "{\"scope\":" + scope + rest + "}";
  }

  private static String session(long id) {
    return "{\"type\":\"IMPORT_SESSION\",\"sessionId\":" + id + "}";
  }

  private static String batch(long id) {
    return "{\"type\":\"IMPORT_BATCH\",\"batchId\":" + id + "}";
  }

  private long newSession(Cookie cookie) throws Exception {
    return sent(cookie, SESSIONS, "{}", 201).get("sessionId").longValue();
  }

  private long file(Cookie cookie, long session, String prefix, int rows) throws Exception {
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        multipart("/api/import-batches")
                            .file(
                                new MockMultipartFile(
                                    "file",
                                    prefix + ".csv",
                                    "application/octet-stream",
                                    propertyCsv(rows(prefix, rows))))
                            .param("targetType", "PROPERTY")
                            .param("sessionId", String.valueOf(session))
                            .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("batchId")
            .longValue();
    confirmMapping(cookie, id, PROPERTY_MAPPING);
    return id;
  }

  private static String[] rows(String prefix, int rows) {
    return IntStream.rangeClosed(1, rows)
        .mapToObj(i -> prefix + "-" + i + "," + prefix + i + ",,,,,,")
        .toArray(String[]::new);
  }

  private void execute(Cookie cookie, long session, long... files) throws Exception {
    sent(cookie, SESSIONS + "/" + session + "/execute", sessionFiles(files), 200);
    for (long file : files) {
      assertThat(batchStatus(file)).isEqualTo("COMPLETED");
    }
  }

  private long imported(Cookie cookie, String prefix, int rows) throws Exception {
    long batch = readyPropertyBatch(cookie, rows(prefix, rows));
    executeBatch(cookie, batch);
    return batch;
  }

  private void fillAddresses() {
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 ' || id WHERE registration_stage = 'DRAFT'");
  }

  private void clearManagers() {
    jdbcTemplate.update("UPDATE property SET managing_membership_id = NULL");
  }

  private long property(String name) {
    return jdbcTemplate.queryForObject("SELECT id FROM property WHERE name = ?", Long.class, name);
  }

  private String stage(String name) {
    return jdbcTemplate.queryForObject(
        "SELECT registration_stage FROM property WHERE name = ?", String.class, name);
  }

  private List<Long> managers(String prefix) {
    return jdbcTemplate.queryForList(
        "SELECT managing_membership_id FROM property WHERE name LIKE ? ORDER BY id",
        Long.class,
        prefix + "%");
  }

  private List<Long> occupy(TestData.Staff staff) {
    List<Long> held = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      held.add(
          jobs.insert(
              new NewJob(
                  staff.office().getId(),
                  BulkJobKind.PROPERTY_ACTIVATE,
                  null,
                  null,
                  false,
                  null,
                  staff.membership().getId(),
                  staff.principal().role().name()),
              List.of(new VersionedId(999_999L + i, 0)),
              Instant.now()));
    }
    return held;
  }

  private void release(List<Long> held) {
    held.forEach(id -> jdbcTemplate.update("DELETE FROM bulk_job WHERE id = ?", id));
  }

  private static void assertCounts(
      JsonNode run, String status, int total, int succeeded, int unchanged, int failed) {
    assertThat(run.get("status").asString()).as(run.toString()).isEqualTo(status);
    assertThat(run.get("total").intValue()).isEqualTo(total);
    assertThat(run.get("succeeded").intValue()).isEqualTo(succeeded);
    assertThat(run.get("unchanged").intValue()).isEqualTo(unchanged);
    assertThat(run.get("failed").intValue()).isEqualTo(failed);
    assertThat(run.get("processed").intValue()).isEqualTo(succeeded + unchanged + failed);
    assertThat(run.get("remaining").intValue()).isEqualTo(total - succeeded - unchanged - failed);
    int reasons = 0;
    for (JsonNode reason : run.get("reasons")) {
      reasons += reason.get("count").intValue();
    }
    assertThat(reasons).isEqualTo(failed);
  }

  private static List<String> reasons(JsonNode run) {
    return grouped(run, "reasons");
  }

  private static List<String> grouped(JsonNode run, String field) {
    List<String> found = new ArrayList<>();
    run.get(field)
        .forEach(
            reason ->
                found.add(reason.get("reason").asString() + ":" + reason.get("count").intValue()));
    return found;
  }

  private void onItem(int itemNo, Runnable step) {
    AtomicBoolean used = new AtomicBoolean();
    BulkJobProcessor target = AopTestUtils.getUltimateTargetObject(processor);
    doAnswer(
            invocation -> {
              if (used.compareAndSet(false, true)) {
                CompletableFuture.runAsync(step).join();
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .processItem(
            any(), any(), anyInt(), argThat(item -> item != null && item.itemNo() == itemNo));
  }

  private void subscribe(TestData.Staff staff) {
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'ACTIVE')",
        staff.office().getId());
  }

  private void subscription(TestData.Staff staff, String status) {
    jdbcTemplate.update(
        "UPDATE subscription SET status = ? WHERE office_id = ?", status, staff.office().getId());
  }

  private void allow(Cookie boss, TestData.Staff staff, boolean allowed) {
    try {
      mockMvc
          .perform(
              jsonPutAs(
                  "/api/import-permissions/" + staff.membership().getId(),
                  "{\"allowed\":" + allowed + "}",
                  boss,
                  null))
          .andExpect(status().isOk());
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  @Test
  void 묶음의_파일이_여럿이어도_한_번_눌러_끝까지_활성화하고_합계와_파일별_까닭을_보여_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long session = newSession(member);
    long first = file(member, session, "가", 5);
    long second = file(member, session, "나", 2);
    execute(member, session, first, second);
    fillAddresses();
    clearManagers();
    jdbcTemplate.update("UPDATE property SET address = NULL WHERE name = '가5'");
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE name = '나2'",
        owner.membership().getId());

    JsonNode preview = sent(boss, URL + "/preview", body(session(session), ""), 200);
    assertThat(preview.get("files").intValue()).isEqualTo(2);
    assertThat(preview.get("waitingFiles").intValue()).isZero();
    assertThat(preview.get("total").intValue()).isEqualTo(7);
    assertThat(preview.get("ready").intValue()).isEqualTo(6);
    assertThat(preview.get("unassigned").intValue()).isEqualTo(6);
    assertThat(reasons(preview)).containsExactlyInAnyOrder("ADDRESS_REQUIRED:1", "READY:6");
    JsonNode suggested = preview.get("suggestedManager");
    assertThat(suggested.get("membershipId").longValue()).isEqualTo(agent.membership().getId());
    assertThat(suggested.get("basis").asString()).isEqualTo("IMPORTER");
    assertThat(preview.get("activeActivationId").isNull()).isTrue();
    assertThat(count("property_activation")).isZero();

    long id = start(boss, session(session));

    JsonNode done = run(boss, id);
    assertCounts(done, "COMPLETED", 7, 6, 0, 1);
    assertThat(done.get("files").intValue()).isEqualTo(2);
    assertThat(done.get("finishedFiles").intValue()).isEqualTo(2);
    assertThat(done.get("waitingFiles").intValue()).isZero();
    assertThat(done.get("addedFiles").intValue()).isZero();
    assertThat(done.get("undoable").booleanValue()).isTrue();
    assertThat(reasons(done)).containsExactly("ADDRESS_REQUIRED:1");
    JsonNode files = json(boss, URL + "/" + id + "/files").get("items");
    assertThat(files).hasSize(2);
    assertThat(files.get(0).get("batchId").longValue()).isEqualTo(first);
    assertThat(files.get(0).get("total").intValue()).isEqualTo(5);
    assertThat(files.get(0).get("succeeded").intValue()).isEqualTo(4);
    assertThat(reasons(files.get(0))).containsExactly("ADDRESS_REQUIRED:1");
    assertThat(files.get(1).get("status").asString()).isEqualTo("COMPLETED");
    assertThat(files.get(1).get("succeeded").intValue()).isEqualTo(2);
    assertThat(files.get(1).get("reasons")).isEmpty();
    JsonNode left =
        json(boss, URL + "/" + id + "/items?result=FAILED&reason=ADDRESS_REQUIRED&batchId=" + first)
            .get("items");
    assertThat(left).hasSize(1);
    assertThat(left.get(0).get("name").asString()).isEqualTo("가5");
    JsonNode page = json(boss, URL + "/" + id + "/items");
    assertThat(page.get("items")).hasSize(7);
    assertThat(page.get("nextCursor").isNull()).isTrue();

    long importer = agent.membership().getId();
    assertThat(managers("가")).containsExactly(importer, importer, importer, importer, null);
    assertThat(managers("나")).containsExactly(importer, owner.membership().getId());
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT kind || ' ' || status FROM bulk_job", String.class))
        .containsExactly("PROPERTY_ACTIVATE COMPLETED");
    assertThat(count("bulk_job")).isEqualTo(3);
    assertThat(json(boss, "/api/bulk-jobs").get("items")).isEmpty();
    long child = jdbcTemplate.queryForObject("SELECT min(id) FROM bulk_job", Long.class);
    assertError(
        mockMvc.perform(authedGet("/api/bulk-jobs/" + child, boss)), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT recipient_user_id FROM notification"
                    + " WHERE notification_type = 'ASSIGNEE_CHANGED'",
                Long.class))
        .containsExactly(agent.user().getId());

    for (String scope : List.of("", "&searchScope=VISIT")) {
      mockMvc
          .perform(
              authedGet("/api/properties?registrationStage=ACTIVE&page=1&keyword=가" + scope, boss))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.totalElements").value(4));
    }
  }

  @Test
  void 매물별_결과는_여러_작은_작업에_걸쳐도_빠짐이나_겹침_없이_이어_읽는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = start(cookie, batch(imported(cookie, "가", 27)));
    assertCounts(run(cookie, id), "COMPLETED", 27, 0, 0, 27);
    String url = URL + "/" + id + "/items?result=FAILED&reason=ADDRESS_REQUIRED&size=";

    JsonNode first = json(cookie, url + 25);
    assertThat(first.get("items")).hasSize(25);
    JsonNode rest = json(cookie, url + 25 + "&cursor=" + first.get("nextCursor").asString());
    assertThat(rest.get("items")).hasSize(2);
    assertThat(rest.get("nextCursor").isNull()).isTrue();
    List<Long> seen = new ArrayList<>();
    first.get("items").forEach(row -> seen.add(row.get("propertyId").longValue()));
    rest.get("items").forEach(row -> seen.add(row.get("propertyId").longValue()));
    assertThat(seen)
        .containsExactlyInAnyOrderElementsOf(
            jdbcTemplate.queryForList("SELECT id FROM property", Long.class));

    assertError(mockMvc.perform(authedGet(url + 20, cookie)), ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 가져오기_전에_눌러_두면_실행한_파일과_나중에_붙은_파일까지_이어서_활성화한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long session = newSession(cookie);
    long first = file(cookie, session, "가", 2);
    assertError(
        mockMvc.perform(jsonPostAs(URL, body(session(session), ",\"afterImport\":false"), cookie)),
        ErrorCode.INVALID_TRANSITION);

    long id = start(cookie, session(session));
    JsonNode waiting = run(cookie, id);
    assertThat(waiting.get("status").asString()).isEqualTo("WAITING");
    assertThat(waiting.get("total").isNull()).isTrue();
    assertThat(waiting.get("remaining").isNull()).isTrue();
    assertThat(waiting.get("waitingFiles").intValue()).isEqualTo(1);
    assertThat(waiting.get("waitingUntil").isNull()).isFalse();

    List<Long> held = occupy(owner);
    long second = file(cookie, session, "나", 1);
    assertThat(run(cookie, id).get("files").intValue()).isEqualTo(2);
    execute(cookie, session, first, second);
    JsonNode queued = run(cookie, id);
    assertThat(queued.get("total").intValue()).isEqualTo(3);
    assertThat(queued.get("processed").intValue()).isZero();
    fillAddresses();
    release(held);
    runner.dispatch(id);

    JsonNode done = run(cookie, id);
    assertCounts(done, "COMPLETED", 3, 3, 0, 0);
    assertThat(done.get("addedFiles").intValue()).isZero();

    file(cookie, session, "다", 1);
    assertThat(run(cookie, id).get("addedFiles").intValue()).isEqualTo(1);
    assertThat(
            json(cookie, URL + "?sessionId=" + session)
                .get("items")
                .get(0)
                .get("addedFiles")
                .intValue())
        .isEqualTo(1);
    long next = start(cookie, session(session));
    assertThat(next).isNotEqualTo(id);
    assertThat(run(cookie, next).get("status").asString()).isEqualTo("WAITING");
  }

  @Test
  void 실행하지_않은_묶음은_기한이_지나면_멈추고_취소하면_가져와도_활성화하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long session = newSession(cookie);
    long file = file(cookie, session, "가", 1);
    long id = start(cookie, session(session));
    jdbcTemplate.update(
        "UPDATE property_activation SET waiting_since = now() - interval '71 hours'");
    runner.dispatch(id);
    assertThat(run(cookie, id).get("status").asString()).isEqualTo("WAITING");
    jdbcTemplate.update(
        "UPDATE property_activation SET waiting_since = now() - interval '73 hours'");
    runner.dispatch(id);
    JsonNode stopped = run(cookie, id);
    assertThat(stopped.get("status").asString()).isEqualTo("STOPPED");
    assertThat(stopped.get("stopReason").asString()).isEqualTo("IMPORT_NOT_STARTED");
    assertThat(stopped.get("addedFiles").intValue()).isEqualTo(1);

    long again = start(cookie, session(session));
    assertThat(again).isNotEqualTo(id);
    for (int i = 0; i < 2; i++) {
      assertThat(sent(cookie, URL + "/" + again + "/cancel", "", 200).get("status").asString())
          .isEqualTo("CANCELLED");
    }
    assertError(
        mockMvc.perform(jsonPostAs(URL + "/" + id + "/cancel", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    execute(cookie, session, file);
    fillAddresses();
    runner.dispatch(again);
    assertThat(stage("가1")).isEqualTo("DRAFT");
    assertThat(count("bulk_job")).isZero();
  }

  @Test
  void 여러_탭에서_함께_눌러도_작업은_하나이고_매물마다_한_번만_반영한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = imported(cookie, "가", 4);
    fillAddresses();
    List<Long> versions =
        jdbcTemplate.queryForList("SELECT version FROM property ORDER BY id", Long.class);
    List<Long> held = occupy(owner);
    List<JsonNode> answers = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(4)) {
      Callable<JsonNode> press = () -> sent(cookie, URL, body(batch(batch), ""), 201);
      for (var answer : pool.invokeAll(List.of(press, press, press, press))) {
        answers.add(answer.get());
      }
    }
    assertThat(answers.stream().map(a -> a.get("activationId").longValue()).distinct()).hasSize(1);
    assertThat(answers.stream().filter(a -> a.get("alreadyRunning").booleanValue())).hasSize(3);
    assertThat(count("property_activation")).isEqualTo(1);
    long id = answers.getFirst().get("activationId").longValue();
    assertThat(
            sent(cookie, URL + "/preview", body(batch(batch), ""), 200)
                .get("activeActivationId")
                .longValue())
        .isEqualTo(id);

    release(held);
    try (var pool = Executors.newFixedThreadPool(3)) {
      Callable<Void> wake =
          () -> {
            runner.dispatch(id);
            return null;
          };
      for (var woken : pool.invokeAll(List.of(wake, wake, wake))) {
        woken.get();
      }
    }
    assertCounts(run(cookie, id), "COMPLETED", 4, 4, 0, 0);
    assertThat(count("bulk_job")).isEqualTo(2);
    assertThat(jdbcTemplate.queryForList("SELECT version FROM property ORDER BY id", Long.class))
        .containsExactlyElementsOf(versions.stream().map(version -> version + 1).toList());
  }

  @Test
  void 서버가_도중에_죽어도_다음_주기에_이어서_끝내고_같은_매물을_두_번_바꾸지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = imported(cookie, "가", 5);
    fillAddresses();
    BulkJobProcessor target = AopTestUtils.getUltimateTargetObject(processor);
    doThrow(new Crash())
        .doCallRealMethod()
        .when(target)
        .processItem(any(), any(), anyInt(), argThat(item -> item != null && item.itemNo() == 2));
    long id = start(cookie, batch(batch));
    JsonNode cut = run(cookie, id);
    assertThat(cut.get("status").asString()).isEqualTo("RUNNING");
    assertThat(cut.get("processed").intValue()).isEqualTo(1);

    jdbcTemplate.update("UPDATE bulk_job SET updated_at = now() - interval '10 minutes'");
    jdbcTemplate.update("DELETE FROM shedlock WHERE name LIKE 'staff-work-%'");
    poller.poll();

    assertCounts(run(cookie, id), "COMPLETED", 5, 5, 0, 0);
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(DISTINCT version) FROM property", Long.class))
        .isEqualTo(1);

    long next = imported(cookie, "나", 1);
    fillAddresses();
    List<Long> held = occupy(owner);
    long lost = start(cookie, batch(next));
    release(held);
    jdbcTemplate.update(
        "UPDATE property_activation SET updated_at = now() - interval '1 minute' WHERE id = ?",
        lost);
    jdbcTemplate.update("DELETE FROM shedlock WHERE name LIKE 'staff-work-%'");
    poller.poll();
    assertCounts(run(cookie, lost), "COMPLETED", 1, 1, 0, 0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"PERMISSION_REVOKED", "OFFICE_WRITE_RESTRICTED", "SUBPROCESSING_CONSENT_REQUIRED"})
  void 도중에_권한이나_구독이나_동의가_바뀌면_멈추고_풀린_뒤_다시_누르면_남은_것만_한다(String reason) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    subscribe(owner);
    long batch = imported(member, "가", 5);
    fillAddresses();
    ImportWriteGate consent = AopTestUtils.getUltimateTargetObject(gate);
    onItem(
        2,
        () -> {
          switch (reason) {
            case "PERMISSION_REVOKED" -> allow(boss, agent, false);
            case "OFFICE_WRITE_RESTRICTED" -> subscription(owner, "SUSPENDED");
            default ->
                doThrow(new BusinessException(ErrorCode.SUBPROCESSING_CONSENT_REQUIRED))
                    .when(consent)
                    .requireOfficeWritable(anyLong());
          }
        });

    long id = start(member, batch(batch));

    JsonNode stopped = run(boss, id);
    assertCounts(stopped, "STOPPED", 5, 1, 0, 0);
    assertThat(stopped.get("stopReason").asString()).isEqualTo(reason);
    assertThat(stopped.get("cancellable").booleanValue()).isFalse();

    subscription(owner, "ACTIVE");
    allow(boss, agent, true);
    doCallRealMethod().when(consent).requireOfficeWritable(anyLong());
    long again = start(member, batch(batch));
    assertCounts(run(boss, again), "COMPLETED", 4, 4, 0, 0);
  }

  @Test
  void 가져온_직원이_담당할_수_없으면_대표를_제안하고_고른_담당자는_빈_매물에만_넣는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    long first = imported(cookieOf(agent), "가", 2);
    fillAddresses();
    jdbcTemplate.update("UPDATE property SET managing_membership_id = NULL WHERE name = '가1'");
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE name = '가2'",
        other.membership().getId());
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', version = version + 1 WHERE id = ?",
        agent.membership().getId());

    JsonNode suggested =
        sent(boss, URL + "/preview", body(batch(first), ""), 200).get("suggestedManager");
    assertThat(suggested.get("membershipId").longValue()).isEqualTo(owner.membership().getId());
    assertThat(suggested.get("basis").asString()).isEqualTo("OWNER");
    assertCounts(run(boss, start(boss, batch(first))), "COMPLETED", 2, 2, 0, 0);
    assertThat(managers("가"))
        .containsExactly(owner.membership().getId(), other.membership().getId());

    long second = imported(boss, "나", 2);
    fillAddresses();
    jdbcTemplate.update("UPDATE property SET managing_membership_id = NULL WHERE name = '나1'");
    long chosen = other.membership().getId();
    long id =
        sent(boss, URL, body(batch(second), ",\"managingMembershipId\":" + chosen), 201)
            .get("activationId")
            .longValue();
    assertCounts(run(boss, id), "COMPLETED", 2, 2, 0, 0);
    assertThat(managers("나")).containsExactly(chosen, owner.membership().getId());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                URL,
                body(batch(second), ",\"managingMembershipId\":" + agent.membership().getId()),
                boss)),
        ErrorCode.INVALID_REQUEST);
  }

  private void markUnresolved(String name, String issue) {
    assertThat(
            jdbcTemplate.update(
                "UPDATE import_record_link SET saved_values = coalesce(saved_values, '{}'::jsonb)"
                    + " || jsonb_build_object('managerIssue', CAST(? AS text))"
                    + " WHERE target_entity_type = 'PROPERTY' AND target_entity_id = ?",
                issue,
                property(name)))
        .isEqualTo(1);
  }

  @Test
  void 가져온_담당자를_찾지_못한_매물은_따로_세고_고르기_전에는_아무도_저절로_넣지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long other = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    long batch = imported(cookie, "가", 4);
    fillAddresses();
    clearManagers();
    markUnresolved("가1", "MANAGER_NOT_FOUND");
    markUnresolved("가2", "MANAGER_AMBIGUOUS");
    markUnresolved("가3", "MANAGER_NOT_FOUND");
    jdbcTemplate.update("UPDATE property SET managing_membership_id = ? WHERE name = '가3'", other);

    for (String scope :
        List.of(batch(batch), "{\"type\":\"FILTER\",\"property\":{\"keyword\":\"가\"}}")) {
      JsonNode preview = sent(cookie, URL + "/preview", body(scope, ""), 200);
      assertThat(preview.get("total").intValue()).isEqualTo(4);
      assertThat(preview.get("unassigned").intValue()).isEqualTo(1);
      assertThat(preview.get("unresolvedManagers").intValue()).isEqualTo(2);
      assertThat(grouped(preview, "managerIssues"))
          .containsExactly("MANAGER_AMBIGUOUS:1", "MANAGER_NOT_FOUND:1");
      assertThat(reasons(preview)).containsExactly("MANAGER_UNRESOLVED:2", "READY:2");
    }
    List<String> issues = new ArrayList<>();
    json(cookie, "/api/import-batches/" + batch + "/property-activation")
        .get("items")
        .forEach(
            row ->
                issues.add(
                    row.get("name").asString()
                        + (row.get("managerIssue").isNull()
                            ? ""
                            : row.get("managerIssue").asString())));
    assertThat(issues).containsExactly("가1MANAGER_NOT_FOUND", "가2MANAGER_AMBIGUOUS", "가3", "가4");

    String chosen = ",\"unresolvedManagerMembershipId\":" + other;
    assertThat(
            sent(cookie, URL + "/preview", body(batch(batch), chosen), 200).get("ready").intValue())
        .isEqualTo(4);

    JsonNode left = run(cookie, start(cookie, batch(batch)));
    assertCounts(left, "COMPLETED", 4, 2, 0, 2);
    assertThat(reasons(left)).containsExactly("MANAGER_UNRESOLVED:2");
    assertThat(managers("가")).containsExactly(null, null, other, owner.membership().getId());

    JsonNode old =
        sent(
            cookie,
            "/api/import-batches/" + batch + "/property-activation",
            "{\"confirm\":true,\"items\":[" + item("가1", "") + "]}",
            200);
    assertThat(old.get("items").get(0).get("status").asString()).isEqualTo("MANAGER_UNAVAILABLE");
    sent(
        cookie,
        "/api/bulk-jobs",
        "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":" + batch(batch) + "}",
        201);
    assertThat(managers("가")).containsExactly(null, null, other, owner.membership().getId());

    long id = sent(cookie, URL, body(batch(batch), chosen), 201).get("activationId").longValue();
    JsonNode done = run(cookie, id);
    assertCounts(done, "COMPLETED", 2, 2, 0, 0);
    assertThat(done.get("unresolvedManagerMembershipId").longValue()).isEqualTo(other);
    assertThat(managers("가")).containsExactly(other, other, other, owner.membership().getId());
  }

  private String item(String name, String rest) {
    long id = property(name);
    return "{\"propertyId\":"
        + id
        + ",\"version\":"
        + jdbcTemplate.queryForObject("SELECT version FROM property WHERE id = ?", Long.class, id)
        + rest
        + "}";
  }

  private static String items(String... items) {
    return "{\"type\":\"ITEMS\",\"items\":[" + String.join(",", items) + "]}";
  }

  @Test
  void 초안을_골라_모자란_주소를_채우며_활성화하고_보낸_주소는_작업에_남기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    imported(cookie, "가", 6);
    jdbcTemplate.update("UPDATE property SET address = '원래로 1' WHERE name = '가5'");
    String scope =
        items(
            item("가1", ",\"address\":\"채움로 1\""),
            item("가2", ",\"address\":\"채움로 1\""),
            item("가3", ",\"address\":\"채움로 1\",\"duplicateOverrideReason\":\"따로 관리\""),
            item("가4", ",\"address\":\" \""),
            item("가5", ",\"address\":\"다른로 1\""));
    assertThat(
            sent(cookie, URL + "/preview", body(scope, ""), 200)
                .get("suggestedManager")
                .get("basis")
                .asString())
        .isEqualTo("REQUESTER");

    long id = start(cookie, scope);

    JsonNode done = run(cookie, id);
    assertCounts(done, "COMPLETED", 5, 2, 0, 3);
    assertThat(reasons(done))
        .containsExactlyInAnyOrder(
            "DUPLICATE_ADDRESS:1", "ADDRESS_REQUIRED:1", "ADDRESS_ALREADY_SET:1");
    assertThat(List.of(stage("가1"), stage("가2"), stage("가3"), stage("가6")))
        .containsExactly("ACTIVE", "DRAFT", "ACTIVE", "DRAFT");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM bulk_job_item WHERE address IS NOT NULL"
                    + " OR duplicate_override_reason IS NOT NULL",
                Long.class))
        .isZero();

    String one = item("가6", "");
    for (String bad :
        List.of(
            items(),
            items(one, one),
            items(item("가6", ",\"address\":\"" + "가".repeat(501) + "\"")))) {
      assertError(
          mockMvc.perform(jsonPostAs(URL, body(bad, ""), cookie)), ErrorCode.INVALID_REQUEST);
    }
    occupy(owner);
    assertError(
        mockMvc.perform(jsonPostAs(URL, body(items(one), ""), cookie)), ErrorCode.RATE_LIMITED);
    assertThat(count("property_activation")).isEqualTo(1);
  }

  @Test
  void 조건에_맞는_초안은_나누는_크기보다_많아도_모두_처리한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    imported(cookie, "가", 7);
    imported(cookie, "나", 1);
    fillAddresses();
    String scope = "{\"type\":\"FILTER\",\"property\":{\"keyword\":\"가\"}}";
    JsonNode preview = sent(cookie, URL + "/preview", body(scope, ""), 200);
    assertThat(preview.get("total").intValue()).isEqualTo(7);
    assertThat(preview.get("ready").intValue()).isEqualTo(7);

    long id = start(cookie, scope);

    assertCounts(run(cookie, id), "COMPLETED", 7, 7, 0, 0);
    assertThat(count("bulk_job")).isEqualTo(3);
    assertThat(stage("나1")).isEqualTo("DRAFT");
    assertThat(json(cookie, URL + "/" + id + "/files").get("items")).isEmpty();
    assertThat(jdbcTemplate.queryForObject("SELECT filter FROM property_activation", String.class))
        .isNull();
    for (String bad : List.of("{\"archived\":true}", "{\"registrationStage\":\"ACTIVE\"}")) {
      assertError(
          mockMvc.perform(
              jsonPostAs(URL, body("{\"type\":\"FILTER\",\"property\":" + bad + "}", ""), cookie)),
          ErrorCode.INVALID_REQUEST);
    }
  }

  @Test
  void 가져오기가_취소된_파일만_건너뛰고_그_파일_하나만_고른_작업은_멈춘다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long session = newSession(cookie);
    long first = file(cookie, session, "가", 2);
    long second = file(cookie, session, "나", 1);
    execute(cookie, session, first, second);
    fillAddresses();
    List<Long> held = occupy(owner);
    long all = start(cookie, session(session));
    release(held);
    sent(cookie, "/api/import-batches/" + first + "/cancel", "", 200);
    runner.dispatch(all);
    JsonNode done = run(cookie, all);
    assertThat(done.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(stage("나1")).isEqualTo("ACTIVE");

    long alone = readyPropertyBatch(cookie, rows("다", 1));
    long id = start(cookie, batch(alone));
    forceStatus(alone, "CANCELLED");
    runner.dispatch(id);
    JsonNode stopped = run(cookie, id);
    assertThat(stopped.get("status").asString()).isEqualTo("STOPPED");
    assertThat(stopped.get("stopReason").asString()).isEqualTo("IMPORT_CANCELLED");
    assertError(
        mockMvc.perform(jsonPostAs(URL, body(batch(alone), ""), cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 되돌리기는_작업으로_이어지고_그_뒤에_손댄_매물은_까닭과_함께_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long batch = imported(cookie, "가", 6);
    fillAddresses();
    clearManagers();
    long id = start(cookie, batch(batch));
    assertCounts(run(cookie, id), "COMPLETED", 6, 6, 0, 0);

    long edited = property("가1");
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/properties/" + edited,
                "{\"memo\":\"합성 메모\"}",
                cookie,
                jdbcTemplate.queryForObject(
                    "SELECT version FROM property WHERE id = ?", Long.class, edited)))
        .andExpect(status().isOk());
    long shared = property("가2");
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'PROPERTY', ?, ?, ?, now())",
        owner.office().getId(),
        shared,
        agent.membership().getId(),
        owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO entity_lifecycle_event (office_id, entity_type, property_id, event_type,"
            + " creation_source, effective_at, recorded_by_membership_id, correction_reason,"
            + " supersedes_event_id) SELECT office_id, entity_type, property_id, event_type,"
            + " creation_source, effective_at - interval '1 day', recorded_by_membership_id,"
            + " '합성 정정', id FROM entity_lifecycle_event WHERE property_id = ?",
        property("가3"));
    long customer = createCustomer(cookie, "합성관심", null, owner.membership().getId());
    sent(
        cookie,
        "/api/customers/" + customer + "/property-interests",
        "{\"propertyId\":" + property("가4") + ",\"startDate\":\"2026-09-05\"}",
        201);

    String old = "/api/import-batches/" + batch + "/property-activation";
    for (JsonNode item : json(cookie, old).get("items")) {
      boolean touched =
          List.of(edited, shared, property("가3")).contains(item.get("propertyId").longValue());
      if (touched) {
        assertThat(item.get("undoable").booleanValue()).isFalse();
      }
    }
    JsonNode preview =
        sent(
            cookie,
            old + "/undo",
            "{\"confirm\":false,\"items\":["
                + item("가2", "")
                + ","
                + item("가3", "")
                + ","
                + item("가5", "")
                + "]}",
            200);
    List<String> statuses = new ArrayList<>();
    preview.get("items").forEach(item -> statuses.add(item.get("status").asString()));
    assertThat(statuses).containsExactly("FOLLOW_UP_EDIT", "FOLLOW_UP_EDIT", "READY");

    long undo = sent(cookie, URL + "/" + id + "/undo", "", 201).get("activationId").longValue();

    JsonNode undone = run(cookie, undo);
    assertThat(undone.get("kind").asString()).isEqualTo("UNDO");
    assertThat(undone.get("sourceActivationId").longValue()).isEqualTo(id);
    assertCounts(undone, "COMPLETED", 6, 2, 0, 4);
    assertThat(reasons(undone)).containsExactly("FOLLOW_UP_EDIT:3", "IN_USE:1");
    JsonNode file = json(cookie, URL + "/" + undo + "/files").get("items").get(0);
    assertThat(file.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(file.get("succeeded").intValue()).isEqualTo(2);
    assertThat(json(cookie, URL + "/" + undo + "/items?result=FAILED").get("items")).hasSize(4);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name FROM property WHERE registration_stage = 'DRAFT'"
                    + " AND managing_membership_id IS NULL AND address IS NOT NULL ORDER BY name",
                String.class))
        .containsExactly("가5", "가6");

    jdbcTemplate.update("DELETE FROM work_share");
    long retry = sent(cookie, URL + "/" + id + "/undo", "", 201).get("activationId").longValue();
    assertCounts(run(cookie, retry), "COMPLETED", 4, 1, 0, 3);
    assertError(
        mockMvc.perform(jsonPostAs(URL + "/" + retry + "/undo", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 직원은_자기_작업과_자기_파일의_작업만_보고_다른_사무소는_볼_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie colleague = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie stranger = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = imported(member, "가", 1);
    fillAddresses();
    long byBoss = start(boss, batch(batch));

    assertThat(run(member, byBoss).get("status").asString()).isEqualTo("COMPLETED");
    assertThat(json(member, URL).get("items")).hasSize(1);
    for (Cookie other : List.of(colleague, stranger)) {
      assertThat(json(other, URL).get("items")).isEmpty();
      for (String path : List.of("", "/files", "/items")) {
        assertError(
            mockMvc.perform(authedGet(URL + "/" + byBoss + path, other)),
            ErrorCode.RESOURCE_NOT_FOUND);
      }
      for (String path : List.of("/cancel", "/undo")) {
        assertError(
            mockMvc.perform(jsonPostAs(URL + "/" + byBoss + path, "", other)),
            ErrorCode.RESOURCE_NOT_FOUND);
      }
      assertError(
          mockMvc.perform(jsonPostAs(URL, body(batch(batch), ""), other)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
  }

  @Test
  void 끝난_지_90일이_지난_작업은_보이지_않고_정리된다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = imported(cookie, "가", 4);
    fillAddresses();
    long id = start(cookie, batch(batch));
    long kept = start(cookie, batch(batch));
    jdbcTemplate.update(
        "UPDATE property_activation SET finished_at = now() - interval '91 days' WHERE id = ?", id);
    jdbcTemplate.update("UPDATE bulk_job SET finished_at = now() - interval '91 days'");
    assertError(mockMvc.perform(authedGet(URL + "/" + id, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    purger.purge(Instant.now());
    assertThat(jdbcTemplate.queryForList("SELECT id FROM property_activation", Long.class))
        .containsExactly(kept);
    assertThat(count("bulk_job")).isZero();
    assertThat(stage("가1")).isEqualTo("ACTIVE");
  }
}
