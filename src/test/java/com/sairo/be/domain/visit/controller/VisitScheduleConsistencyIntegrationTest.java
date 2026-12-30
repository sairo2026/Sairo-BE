package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.perf.SqlRecorder;
import com.sairo.be.perf.SqlRecordingConfiguration;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import jakarta.servlet.http.Cookie;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@Import(SqlRecordingConfiguration.class)
@TestPropertySource(properties = "sairo.visit.reschedule-recovery.enabled=true")
class VisitScheduleConsistencyIntegrationTest extends VisitOutcomeTestBase {

  private static final String CANCELLED =
      "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}";

  private static final String RECHECK = "a.revoked_at IS NOT NULL OR c.status";

  private static final String AFTERNOONS =
      IntStream.rangeClosed(1, 7)
          .mapToObj(
              day ->
                  "{\"windowType\":\"WEEKDAY\",\"weekday\":"
                      + day
                      + ",\"startsTime\":\"13:00\",\"endsTime\":\"18:00\",\"isException\":false}")
          .collect(Collectors.joining(",", "[", "]"));

  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void 승인이_철회된_방문이_남은_채_마지막_매물을_확정하면_재조율로_둔다() throws Exception {
    LastVisit last = lastVisit();
    RequestFixture f = last.base();
    revoke(f, f.coordinationId(), f.approvalId());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("APPLYING");

    selectNow(last.token(), last.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    requireRevokedReschedule(f.coordinationId(), f.approvalId());
    long kept = itemOfCandidate(f.coordinationId(), f.candidateId());
    assertThat(itemResult(kept)).isEqualTo("SCHEDULED");

    patchResultAsScheduled(f.cookie(), kept, CANCELLED, coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 마지막_확정은_철회와_바뀐_조건을_조회_한_번으로_찾고_그대로면_조건을_평가하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long last = submitAt(f, extra.candidateId(), "14:00", "14:30");

    List<String> earlier =
        statements(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), first);
    List<String> concluding =
        statements(issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()), last);

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
    assertThat(containing(earlier, RECHECK)).isZero();
    assertThat(containing(concluding, RECHECK)).isEqualTo(1);
    assertThat(containing(earlier, "visit_approver_condition")).isPositive();
    assertThat(containing(concluding, "visit_approver_condition"))
        .isEqualTo(containing(earlier, "visit_approver_condition") + 1);
  }

  private List<String> statements(String token, long requestId) throws Exception {
    SqlRecorder.Scenario scenario = SqlRecorder.begin("selection");
    try {
      selectNow(token, requestId)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
    } finally {
      SqlRecorder.end();
    }
    return scenario.byTotalTime().stream()
        .flatMap(stat -> Collections.nCopies((int) stat.count, stat.sql).stream())
        .toList();
  }

  private static long containing(List<String> statements, String text) {
    return statements.stream().filter(sql -> sql.contains(text)).count();
  }

  @Test
  void 철회와_마지막_확정이_겹치면_어느_쪽이_먼저든_재조율로_둔다() throws Exception {
    LastVisit early = lastVisit();
    RequestFixture f = early.base();
    waiting(
            () -> quietly(() -> revoke(f, f.coordinationId(), f.approvalId())),
            () -> selectNow(early.token(), early.requestId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
    requireRevokedReschedule(f.coordinationId(), f.approvalId());

    LastVisit late = lastVisit();
    RequestFixture g = late.base();
    long version = coordinationVersion(g.coordinationId());
    ResultActions revoked =
        waiting(
            () ->
                quietly(
                    () ->
                        selectNow(late.token(), late.requestId())
                            .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"))),
            () -> revocation(g, g.coordinationId(), g.approvalId(), version));
    assertError(revoked, ErrorCode.VERSION_CONFLICT);
    assertThat(coordinationStatus(g.coordinationId())).isEqualTo("CONFIRMED");
    revoke(g, g.coordinationId(), g.approvalId());
    requireRevokedReschedule(g.coordinationId(), g.approvalId());
  }

  @Test
  void 승인자가_조건을_바꿨다가_되돌리면_모두_확정한_일정을_고객이_본다() throws Exception {
    LastVisit last = lastVisit();
    RequestFixture f = last.base();
    String customerToken = reissueCustomerToken(f.cookie(), f.coordinationId());
    putCondition(last, Map.of("windows", AFTERNOONS, "impactAcknowledged", "true"));
    selectNow(last.token(), last.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
    requireConditionReschedule(f.coordinationId());

    putCondition(last, Map.of());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");

    putCondition(last, Map.of("windows", AFTERNOONS, "impactAcknowledged", "true"));
    requireConditionReschedule(f.coordinationId());
    putCondition(last, Map.of());

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
    mockMvc
        .perform(get("/api/public/customer-visit-links/" + customerToken + "/confirmed"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("VALID"))
        .andExpect(jsonPath("$.items.length()").value(2));
  }

  private void requireConditionReschedule(long coordinationId) {
    assertThat(rescheduleOf(coordinationId))
        .containsEntry("status", "RESCHEDULE_REQUIRED")
        .containsEntry("reschedule_trigger_type", "SCHEDULE_CHANGED")
        .containsEntry("reschedule_approval_id", null);
  }

  @Test
  void 조건을_바꾸는_사이_그_방문이_취소되면_재조율로_두지_않는다() throws Exception {
    LastVisit last = lastVisit();
    RequestFixture f = last.base();
    selectNow(last.token(), last.requestId()).andExpect(status().isOk());
    long item = itemOfCandidate(f.coordinationId(), f.candidateId());
    long version = coordinationVersion(f.coordinationId());

    waiting(
            () ->
                quietly(
                    () ->
                        patchResultAsScheduled(f.cookie(), item, CANCELLED, version)
                            .andExpect(status().isOk())),
            () -> condition(last, Map.of("windows", AFTERNOONS)))
        .andExpect(status().isOk());

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 점유자_변경으로_둔_재조율은_조건을_다시_저장해도_풀리지_않는다() throws Exception {
    LastVisit last = lastVisit();
    RequestFixture f = last.base();
    selectNow(last.token(), last.requestId()).andExpect(status().isOk());
    postVersioned(
            coordinationUrl(f.coordinationId()) + "/reschedule",
            "{}",
            f.cookie(),
            coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());

    putCondition(last, Map.of());

    assertThat(rescheduleOf(f.coordinationId()))
        .containsEntry("status", "RESCHEDULE_REQUIRED")
        .containsEntry("reschedule_trigger_type", "OCCUPANT_CHANGED");
  }

  @Test
  void 이동시간이_다른_방문과_겹치는_고객은_병합하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long office = f.owner().office().getId();
    long travelling =
        insertBusyItem(
            f.coordinationId(), f.candidateId(), office, visitDay(), "10:00", "10:30", "10:50");
    long duplicate = customerOf(f, "이수요 중복");
    long other = coordinationOf(f, duplicate);
    insertBusyItem(other, candidateOf(other), office, visitDay(), "10:40", "11:10", null);

    assertError(merge(f.customer(), duplicate, f.cookie()), ErrorCode.SCHEDULE_CONFLICT);
    assertError(merge(duplicate, f.customer(), f.cookie()), ErrorCode.SCHEDULE_CONFLICT);

    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET travel_ends_at = travel_ends_at - interval '10 minutes'"
            + " WHERE id = ?",
        travelling);
    merge(f.customer(), duplicate, f.cookie()).andExpect(status().isOk());
  }

  private record LastVisit(RequestFixture base, String firstToken, String token, long requestId) {}

  private interface Step {
    void run() throws Exception;
  }

  private static void quietly(Step step) {
    try {
      step.run();
    } catch (Exception failed) {
      throw new IllegalStateException(failed);
    }
  }

  private LastVisit lastVisit() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long last = submitAt(f, extra.candidateId(), "14:00", "14:30");
    String firstToken = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    selectNow(firstToken, first).andExpect(status().isOk());
    return new LastVisit(
        f,
        firstToken,
        issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()),
        last);
  }

  private long submitAt(RequestFixture f, long candidateId, String from, String to)
      throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        requestUrl(f.coordinationId()),
                        requestBody(candidateId, visitDay(), from, to),
                        f.cookie()))
                .andExpect(status().isCreated())
                .andReturn())
        .get("requestId")
        .longValue();
  }

  private void revoke(RequestFixture f, long coordinationId, long approvalId) throws Exception {
    revocation(f, coordinationId, approvalId, coordinationVersion(coordinationId))
        .andExpect(status().isOk());
  }

  private ResultActions revocation(
      RequestFixture f, long coordinationId, long approvalId, long version) throws Exception {
    return postVersioned(
        coordinationUrl(coordinationId) + "/access-revocations",
        "{\"approvalId\":"
            + approvalId
            + ",\"revokedAt\":\""
            + minutesAgo(1)
            + "\",\"revocationReason\":\"점유자 요청\"}",
        f.cookie(),
        version);
  }

  private void putCondition(LastVisit last, Map<String, String> overrides) throws Exception {
    condition(last, overrides).andExpect(status().isOk());
  }

  private ResultActions condition(LastVisit last, Map<String, String> overrides) throws Exception {
    return mockMvc.perform(
        jsonPutAs(conditionsUrl(last.firstToken()), conditionJson(false, overrides), null, null));
  }

  private void requireRevokedReschedule(long coordinationId, long approvalId) {
    assertThat(rescheduleOf(coordinationId))
        .containsEntry("status", "RESCHEDULE_REQUIRED")
        .containsEntry("reschedule_trigger_type", "ACCESS_REVOKED")
        .containsEntry("reschedule_approval_id", approvalId);
  }

  private Map<String, Object> rescheduleOf(long coordinationId) {
    return jdbcTemplate.queryForMap(
        "SELECT status, reschedule_trigger_type, reschedule_approval_id FROM visit_coordination"
            + " WHERE id = ?",
        coordinationId);
  }

  private long customerOf(RequestFixture f, String name) {
    return insertCustomer(f.owner().office().getId(), f.owner().membership().getId(), name);
  }

  private long coordinationOf(RequestFixture f, long customerId) throws Exception {
    return createCoordination(
            f.cookie(), customerId, null, today(), today().plusDays(10), f.propertyId())
        .get("coordinationId")
        .longValue();
  }

  private long candidateOf(long coordinationId) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM visit_candidate_property WHERE coordination_id = ?",
        Long.class,
        coordinationId);
  }

  private ResultActions merge(long primary, long merged, Cookie cookie) throws Exception {
    return postVersioned(
        "/api/customers/merge",
        "{\"primaryCustomerId\":"
            + primary
            + ",\"mergedCustomerId\":"
            + merged
            + ",\"conflictResolutionNote\":\"중복 등록\",\"mergedCustomerVersion\":1}",
        cookie,
        1);
  }

  private <R> R waiting(Runnable hold, Callable<R> other) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<R> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    hold.run();
                    Future<R> submitted = pool.submit(other);
                    assertThat(waitsForUs(submitted)).isTrue();
                    return submitted;
                  });
      return running.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private boolean waitsForUs(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() ="
                      + " ANY (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    return waiting;
  }
}
