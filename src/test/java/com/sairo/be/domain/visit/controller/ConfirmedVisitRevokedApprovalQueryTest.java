package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ConfirmedVisitRevokedApprovalQueryTest extends VisitOutcomeTestBase {

  private static final Path QUERY =
      Path.of("src/test/resources/db/checks/confirmed-visit-with-revoked-approval.sql");

  private void requireCounts(Instant from, Instant to, long during, long outside, long later)
      throws Exception {
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            Files.readString(QUERY)
                .replace(":'from_at'", "'" + from + "'")
                .replace(":'to_at'", "'" + to + "'"));
    assertThat(row)
        .containsOnly(
            Map.entry("confirmed_during_count", during),
            Map.entry("confirmed_outside_count", outside),
            Map.entry("revoked_later_count", later));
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

  private void revoke(RequestFixture f) throws Exception {
    postVersioned(
            coordinationUrl(f.coordinationId()) + "/access-revocations",
            "{\"approvalId\":"
                + f.approvalId()
                + ",\"revokedAt\":\""
                + minutesAgo(1)
                + "\",\"revocationReason\":\"점유자 요청\"}",
            f.cookie(),
            coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
  }

  private void confirm(String token, long requestId) throws Exception {
    selectNow(token, requestId)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
  }

  @Test
  void 철회된_승인이_남은_채_옛_코드가_확정한_조율만_시간대로_나눠_센다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long last = submitAt(f, extra.candidateId(), "14:00", "14:30");
    confirm(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), first);
    Instant from = Instant.now().minus(Duration.ofMinutes(10));
    Instant to = Instant.now().plus(Duration.ofMinutes(10));
    revoke(f);
    requireCounts(from, to, 0, 0, 0);

    confirm(issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()), last);

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
    requireCounts(from, to, 1, 0, 0);
    requireCounts(to, to.plusSeconds(60), 0, 1, 0);

    long item = itemOfCandidate(f.coordinationId(), f.candidateId());
    patchResultAsScheduled(
            f.cookie(),
            item,
            "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}",
            coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
    requireCounts(from, to, 0, 0, 0);
  }

  @Test
  void 확정한_뒤_철회된_조율은_따로_세고_재조율이_된_조율은_세지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    confirm(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), submit(f));
    Instant from = Instant.now().minus(Duration.ofMinutes(10));
    Instant to = Instant.now().plus(Duration.ofMinutes(10));
    requireCounts(from, to, 0, 0, 0);

    revoke(f);
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    requireCounts(from, to, 0, 0, 0);

    jdbcTemplate.update(
        "UPDATE visit_coordination SET status = 'CONFIRMED', reschedule_trigger_type = NULL,"
            + " reschedule_reason = NULL, reschedule_raised_at = NULL, reschedule_approval_id ="
            + " NULL WHERE id = ?",
        f.coordinationId());
    requireCounts(from, to, 0, 0, 1);

    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = now() - interval '2 hours',"
            + " scheduled_end_at = now() - interval '1 hour' WHERE coordination_id = ?",
        f.coordinationId());
    requireCounts(from, to, 0, 0, 0);
  }
}
