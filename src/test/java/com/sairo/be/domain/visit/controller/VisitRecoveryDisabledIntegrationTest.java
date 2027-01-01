package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.visit.service.VisitRequestExpiryService;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class VisitRecoveryDisabledIntegrationTest extends VisitOutcomeTestBase {

  private static final String EVENINGS =
      IntStream.rangeClosed(1, 7)
          .mapToObj(
              day ->
                  "{\"windowType\":\"WEEKDAY\",\"weekday\":"
                      + day
                      + ",\"startsTime\":\"17:00\",\"endsTime\":\"18:00\",\"isException\":false}")
          .collect(Collectors.joining(",", "[", "]"));

  @Autowired private VisitRequestExpiryService expiryService;

  private void condition(String token, Map<String, String> overrides) throws Exception {
    mockMvc
        .perform(jsonPutAs(conditionsUrl(token), conditionJson(false, overrides), null, null))
        .andExpect(status().isOk());
  }

  @Test
  void 스위치가_꺼져_있으면_조건이_바뀐_방문이_남아도_마지막_확정은_확정으로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long last =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(f.coordinationId()),
                            requestBody(extra.candidateId(), visitDay(), "13:00", "13:30"),
                            f.cookie()))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();
    String firstToken = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    String lastToken = issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId());
    selectNow(firstToken, first).andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
    condition(firstToken, Map.of("windows", EVENINGS, "impactAcknowledged", "true"));

    selectNow(lastToken, last).andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 스위치가_꺼져_있으면_조건을_되돌려도_시간이_지나도_재조율로_남는다() throws Exception {
    TwoVisits visits = twoConfirmed();
    long coordinationId = visits.base().coordinationId();
    condition(visits.firstToken(), Map.of("windows", EVENINGS, "impactAcknowledged", "true"));
    assertThat(coordinationStatus(coordinationId)).isEqualTo("RESCHEDULE_REQUIRED");

    condition(visits.firstToken(), Map.of());
    assertThat(coordinationStatus(coordinationId)).isEqualTo("RESCHEDULE_REQUIRED");

    startVisit(visits.firstItemId());
    jdbcTemplate.update(
        "UPDATE visit_coordination SET reschedule_raised_at = now() - interval '3 hours' WHERE id"
            + " = ?",
        coordinationId);
    assertThat(expiryService.recoverPassedReschedules()).isZero();
    assertThat(coordinationStatus(coordinationId)).isEqualTo("RESCHEDULE_REQUIRED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_coordination_status_history WHERE coordination_id = ?"
                    + " AND from_status = 'RESCHEDULE_REQUIRED'",
                coordinationId))
        .isZero();
  }
}
