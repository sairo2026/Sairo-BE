package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

/** 같은 방문·같은 출입승인에 동시에 들어온 선택과 변경 신청이 한 번만 반영되는지 실제 스레드로 검사한다. */
@IntegrationTest
class VisitConcurrencyIntegrationTest extends VisitOutcomeTestBase {

  private record Reply(int status, String code) {}

  private List<Reply> race(List<Callable<MvcResult>> calls) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(calls.size());
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<MvcResult>> futures = new ArrayList<>();
      for (Callable<MvcResult> call : calls) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return call.call();
                }));
      }
      start.countDown();
      List<Reply> replies = new ArrayList<>();
      for (Future<MvcResult> future : futures) {
        MvcResult result = future.get(60, TimeUnit.SECONDS);
        int status = result.getResponse().getStatus();
        String code = status >= 400 ? AuthFlowSupport.json(result).get("code").asString() : null;
        replies.add(new Reply(status, code));
      }
      return replies;
    } finally {
      pool.shutdownNow();
    }
  }

  private Callable<MvcResult> selectCall(String token, long requestId, long version) {
    return () -> select(token, requestId, version, selectBody(requestId)).andReturn();
  }

  private static List<Integer> statuses(List<Reply> replies) {
    return replies.stream().map(Reply::status).toList();
  }

  private static String conflictCode(List<Reply> replies) {
    return replies.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().code();
  }

  @Test
  void 같은_신청을_두_선택_요청이_동시에_확정하려_하면_한_번만_확정되고_나머지는_409다() throws Exception {
    SelectionFixture s = selectionFixture();
    long version = requestVersion(s.requestId());

    List<Reply> replies =
        race(
            List.of(
                selectCall(s.token(), s.requestId(), version),
                selectCall(s.token(), s.requestId(), version)));

    assertThat(statuses(replies)).containsExactlyInAnyOrder(200, 409);
    assertThat(conflictCode(replies))
        .isIn(ErrorCode.VISIT_REQUEST_INVALID_STATE.name(), ErrorCode.VERSION_CONFLICT.name());
    assertThat(requestStatus(s.requestId())).isEqualTo("CONFIRMED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_selection WHERE request_id = ?", s.requestId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_revalidation WHERE request_id = ?",
                s.requestId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_status_history WHERE request_id = ? AND"
                    + " to_status = 'CONFIRMED'",
                s.requestId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE coordination_id = ? AND"
                    + " confirmed_request_id = ?",
                s.coordinationId(),
                s.requestId()))
        .isEqualTo(1L);
  }

  @Test
  void 같은_확정_방문의_변경_신청을_동시에_재승인하면_기존_방문은_한_번만_대체된다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    long changeId = submitChange(s.cookie(), item, "14:00", "14:30");
    long version = requestVersion(changeId);

    List<Reply> replies =
        race(
            List.of(
                selectCall(s.token(), changeId, version),
                selectCall(s.token(), changeId, version)));

    assertThat(statuses(replies)).containsExactlyInAnyOrder(200, 409);
    assertThat(conflictCode(replies))
        .isIn(ErrorCode.VISIT_REQUEST_INVALID_STATE.name(), ErrorCode.VERSION_CONFLICT.name());
    assertThat(requestStatus(changeId)).isEqualTo("CONFIRMED");
    assertThat(itemResult(item)).isEqualTo("CANCELLED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?"
                    + " AND cancel_reason_code = 'CHANGE_REPLACED'",
                item))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_status_history WHERE request_id = ? AND"
                    + " to_status = 'CANCELLED'",
                s.requestId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE coordination_id = ? AND result ="
                    + " 'SCHEDULED'",
                s.coordinationId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE confirmed_request_id = ?",
                changeId))
        .isEqualTo(1L);
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 같은_확정_방문에_변경_신청을_동시에_내면_하나만_접수된다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    Map<String, Object> before = itemSnapshot(item);
    Callable<MvcResult> submit =
        () ->
            mockMvc
                .perform(
                    jsonPostAs(
                        itemUrl(item) + "/change-requests",
                        changeBody("14:00", "14:30"),
                        s.cookie()))
                .andReturn();

    List<Reply> replies = race(List.of(submit, submit));

    assertThat(statuses(replies)).containsExactlyInAnyOrder(201, 409);
    assertThat(conflictCode(replies)).isEqualTo(ErrorCode.VISIT_REQUEST_DUPLICATE_ACTIVE.name());
    assertThat(
            count(
                "SELECT count(*) FROM visit_request WHERE replaces_schedule_item_id = ? AND"
                    + " request_kind = 'CHANGE' AND status = 'PENDING'",
                item))
        .isEqualTo(1L);
    assertThat(itemSnapshot(item)).isEqualTo(before);
    assertThat(requestStatus(s.requestId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 겹치는_경쟁_신청을_동시에_선택하면_하나만_확정되고_마감된_신청은_빈자리가_생겨도_자동_승격되지_않으며_무관한_신청은_그대로다() throws Exception {
    SelectionFixture s = selectionFixture();
    var agentCookie = cookieOf(staffIn(s.base().owner().office(), OfficeMembershipRole.AGENT));
    SecondRequest rival = secondRequest(s.base(), agentCookie, "10:10", "10:40", 9, 17);
    SecondRequest unrelated = secondRequest(s.base(), agentCookie, "14:00", "14:30", 9, 17);
    Map<String, Object> unrelatedBefore = requestSnapshot(unrelated.requestId());

    List<Reply> replies =
        race(
            List.of(
                selectCall(s.token(), s.requestId(), requestVersion(s.requestId())),
                selectCall(s.token(), rival.requestId(), requestVersion(rival.requestId()))));

    assertThat(statuses(replies)).containsExactlyInAnyOrder(200, 409);
    boolean firstWon = "CONFIRMED".equals(requestStatus(s.requestId()));
    long winner = firstWon ? s.requestId() : rival.requestId();
    long loser = firstWon ? rival.requestId() : s.requestId();
    long winnerCoordination = firstWon ? s.coordinationId() : rival.coordinationId();
    long loserCandidate = firstWon ? rival.candidateId() : s.candidateId();
    assertThat(requestStatus(winner)).isEqualTo("CONFIRMED");
    assertThat(requestStatus(loser)).isEqualTo("TIME_CLOSED");
    assertThat(requestSnapshot(unrelated.requestId())).isEqualTo(unrelatedBefore);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE result = 'SCHEDULED' AND"
                    + " candidate_property_id IN (?, ?)",
                s.candidateId(),
                rival.candidateId()))
        .isEqualTo(1L);
    Map<String, Object> loserClosed = requestSnapshot(loser);

    long winnerItem = scheduledItem(winnerCoordination);
    patchResultAsScheduled(
            s.cookie(),
            winnerItem,
            "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}",
            coordinationVersion(winnerCoordination))
        .andExpect(status().isOk());

    assertThat(requestSnapshot(loser)).isEqualTo(loserClosed);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE candidate_property_id = ?",
                loserCandidate))
        .isZero();
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND notice_type ="
                    + " 'SLOT_REOPENED'",
                loser))
        .isEqualTo(firstWon ? 2L : 1L);
    assertThat(requestSnapshot(unrelated.requestId())).isEqualTo(unrelatedBefore);
  }
}
