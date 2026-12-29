package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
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
  void 확정한_방문이_승인자의_새_조건에_맞지_않으면_마지막_매물을_확정해도_재조율로_둔다() throws Exception {
    LastVisit last = lastVisit();
    RequestFixture f = last.base();
    toAfternoons(last).andExpect(status().isOk());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("APPLYING");

    selectNow(last.token(), last.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    requireChangedReschedule(f.coordinationId());
    long kept = itemOfCandidate(f.coordinationId(), f.candidateId());
    assertThat(itemResult(kept)).isEqualTo("SCHEDULED");

    patchResultAsScheduled(f.cookie(), kept, CANCELLED, coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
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
  void 조건_변경과_마지막_확정이_겹치면_어느_쪽이_먼저든_재조율로_둔다() throws Exception {
    LastVisit early = lastVisit();
    waiting(
            () -> quietly(() -> toAfternoons(early).andExpect(status().isOk())),
            () -> selectNow(early.token(), early.requestId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
    requireChangedReschedule(early.base().coordinationId());

    LastVisit late = lastVisit();
    waiting(
            () ->
                quietly(
                    () ->
                        selectNow(late.token(), late.requestId())
                            .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"))),
            () -> toAfternoons(late))
        .andExpect(status().isOk());
    requireChangedReschedule(late.base().coordinationId());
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

  private ResultActions toAfternoons(LastVisit last) throws Exception {
    return mockMvc.perform(
        jsonPutAs(
            conditionsUrl(last.firstToken()),
            conditionJson(false, Map.of("windows", AFTERNOONS, "impactAcknowledged", "true")),
            null,
            null));
  }

  private void requireChangedReschedule(long coordinationId) {
    assertThat(rescheduleOf(coordinationId))
        .containsEntry("status", "RESCHEDULE_REQUIRED")
        .containsEntry("reschedule_trigger_type", "SCHEDULE_CHANGED")
        .containsEntry("reschedule_approval_id", null);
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
