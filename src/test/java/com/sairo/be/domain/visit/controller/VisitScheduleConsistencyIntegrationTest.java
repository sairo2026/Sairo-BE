package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.visit.service.ScheduleLockKeys;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class VisitScheduleConsistencyIntegrationTest extends VisitOutcomeTestBase {

  private static final String CANCELLED =
      "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}";

  private static final String AFTERNOONS =
      IntStream.rangeClosed(1, 7)
          .mapToObj(
              day ->
                  "{\"windowType\":\"WEEKDAY\",\"weekday\":"
                      + day
                      + ",\"startsTime\":\"13:00\",\"endsTime\":\"18:00\",\"isException\":false}")
          .collect(Collectors.joining(",", "[", "]"));

  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AdvisoryLock advisoryLock;

  @Test
  void 승인이_철회된_방문이_남은_채_마지막_매물을_확정하면_재조율로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long last = submitAt(f, extra.candidateId(), "14:00", "14:30");
    selectNow(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), first)
        .andExpect(status().isOk());
    revoke(f, f.coordinationId(), f.approvalId());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("APPLYING");

    selectNow(issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()), last)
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
  void 확정한_방문이_승인자의_새_조건에_맞지_않으면_마지막_매물을_확정해도_재조율로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long last = submitAt(f, extra.candidateId(), "14:00", "14:30");
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    selectNow(token, first).andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPutAs(
                conditionsUrl(token),
                conditionJson(false, Map.of("windows", AFTERNOONS, "impactAcknowledged", "true")),
                null,
                null))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("APPLYING");

    selectNow(issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()), last)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(rescheduleOf(f.coordinationId()))
        .containsEntry("status", "RESCHEDULE_REQUIRED")
        .containsEntry("reschedule_trigger_type", "SCHEDULE_CHANGED")
        .containsEntry("reschedule_approval_id", null);
    long kept = itemOfCandidate(f.coordinationId(), f.candidateId());
    assertThat(itemResult(kept)).isEqualTo("SCHEDULED");

    patchResultAsScheduled(f.cookie(), kept, CANCELLED, coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 출입승인_철회는_승인을_기다리는_동안_조율을_잡고_있지_않는다() throws Exception {
    RequestFixture f = confirmed().base();

    waiting(
        () -> lockRow("property_access_approval", f.approvalId(), ""),
        () -> {
          revoke(f, f.coordinationId(), f.approvalId());
          return true;
        },
        () -> lockRow("visit_coordination", f.coordinationId(), " NOWAIT"));

    requireRevokedReschedule(f.coordinationId(), f.approvalId());
  }

  @Test
  void 다른_조율의_신청을_마감하는_선택은_조율을_번호_순서로_잠근다() throws Exception {
    RequestFixture f = requestFixture();
    long pending = submit(f);
    SecondRequest later = secondRequest(f, f.cookie(), "10:00", "10:30", 9, 12);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    waiting(
            () -> lockRow("visit_coordination", f.coordinationId(), ""),
            () -> selectNow(token, later.requestId()),
            () -> lockRow("visit_coordination", later.coordinationId(), " NOWAIT"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(requestStatus(pending)).isEqualTo("TIME_CLOSED");
  }

  @Test
  void 결과를_적는_사이_남은_방문의_승인이_철회되면_확정으로_되돌리지_않는다() throws Exception {
    TwoVisits visits = twoConfirmed();
    RequestFixture f = visits.base();
    long secondApproval =
        jdbcTemplate.queryForObject(
            "SELECT r.approval_id FROM visit_schedule_item si JOIN visit_request r ON r.id ="
                + " si.confirmed_request_id WHERE si.id = ?",
            Long.class,
            visits.secondItemId());
    revoke(f, f.coordinationId(), secondApproval);
    long other = anotherCoordination(f, "김철회");
    long version = coordinationVersion(f.coordinationId());

    waiting(
            () -> revokeQuietly(f, other, f.approvalId()),
            () -> patchResultAsScheduled(f.cookie(), visits.secondItemId(), CANCELLED, version),
            () -> {})
        .andExpect(status().isOk());

    assertThat(itemResult(visits.secondItemId())).isEqualTo("CANCELLED");
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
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

  @Test
  void 고객_병합은_그_고객의_방문_확정이_끝날_때까지_기다린다() throws Exception {
    RequestFixture f = requestFixture();
    long primary = customerOf(f, "박대표");
    long merged = customerOf(f, "박중복");

    waiting(
            () ->
                advisoryLock.lockForTransaction(
                    ScheduleLockKeys.customer(f.owner().office().getId(), merged)),
            () -> merge(primary, merged, f.cookie()),
            () -> {})
        .andExpect(status().isOk());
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
    postVersioned(
            coordinationUrl(coordinationId) + "/access-revocations",
            "{\"approvalId\":"
                + approvalId
                + ",\"revokedAt\":\""
                + minutesAgo(1)
                + "\",\"revocationReason\":\"점유자 요청\"}",
            f.cookie(),
            coordinationVersion(coordinationId))
        .andExpect(status().isOk());
  }

  private void revokeQuietly(RequestFixture f, long coordinationId, long approvalId) {
    try {
      revoke(f, coordinationId, approvalId);
    } catch (Exception failed) {
      throw new IllegalStateException(failed);
    }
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

  private long anotherCoordination(RequestFixture f, String customerName) throws Exception {
    return coordinationOf(f, customerOf(f, customerName));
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

  private <R> R waiting(Runnable hold, Callable<R> other, Runnable whileWaiting) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<R> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    hold.run();
                    Future<R> submitted = pool.submit(other);
                    assertThat(waitsForUs(submitted)).isTrue();
                    whileWaiting.run();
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

  private void lockRow(String table, long id, String option) {
    jdbcTemplate.queryForObject(
        "SELECT id FROM " + table + " WHERE id = ? FOR UPDATE" + option, Long.class, id);
  }
}
