package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.visit.service.VisitRequestExpiryService;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class VisitRevocationRecoveryIntegrationTest extends VisitOutcomeTestBase {

  private static final String CANCELLED =
      "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}";

  private static final String MORNINGS =
      IntStream.rangeClosed(1, 7)
          .mapToObj(
              day ->
                  "{\"windowType\":\"WEEKDAY\",\"weekday\":"
                      + day
                      + ",\"startsTime\":\"09:00\",\"endsTime\":\"12:00\",\"isException\":false}")
          .collect(Collectors.joining(",", "[", "]"));

  enum Revoked {
    AFTER_ALL_CONFIRMED,
    BEFORE_LAST_CONFIRMED
  }

  private record Visit(long requestId, long candidateId, long approvalId, String token) {}

  @Autowired private VisitRequestExpiryService expiryService;

  private final List<String> observed = new ArrayList<>();
  private RequestFixture f;
  private String customerToken;
  private Visit first;
  private Visit second;
  private Visit third;

  @BeforeEach
  void setUpVisits() throws Exception {
    f = requestFixture();
    ExtraCandidate b = addCandidateWithApproval(f);
    ExtraCandidate c = addCandidateWithApproval(f);
    customerToken = reissueCustomerToken(f.cookie(), f.coordinationId());
    first =
        new Visit(
            submit(f),
            f.candidateId(),
            f.approvalId(),
            issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()));
    second = visit(b, "14:00", "14:30");
    third = visit(c, "15:00", "15:30");
    confirm(first);
    confirm(second);
  }

  private Visit visit(ExtraCandidate candidate, String from, String to) throws Exception {
    long requestId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(f.coordinationId()),
                            requestBody(candidate.candidateId(), visitDay(), from, to),
                            f.cookie()))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();
    return new Visit(
        requestId,
        candidate.candidateId(),
        candidate.approvalId(),
        issueApproverToken(f.cookie(), candidate.propertyId(), candidate.approvalId()));
  }

  private void confirm(Visit visit) throws Exception {
    selectNow(visit.token(), visit.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
  }

  private void revokeFirst() throws Exception {
    postVersioned(
            coordinationUrl(f.coordinationId()) + "/access-revocations",
            "{\"approvalId\":"
                + first.approvalId()
                + ",\"revokedAt\":\""
                + minutesAgo(1)
                + "\",\"revocationReason\":\"점유자 요청\"}",
            f.cookie(),
            coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
  }

  private long itemOf(Visit visit) {
    return itemOfCandidate(f.coordinationId(), visit.candidateId());
  }

  private void result(Visit visit, String body) throws Exception {
    patchResultAsScheduled(f.cookie(), itemOf(visit), body, coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk());
  }

  private void conditionOfSecond(Map<String, String> overrides) throws Exception {
    mockMvc
        .perform(
            jsonPutAs(conditionsUrl(second.token()), conditionJson(false, overrides), null, null))
        .andExpect(status().isOk());
  }

  private String view(String token) throws Exception {
    JsonNode body =
        AuthFlowSupport.json(
            mockMvc
                .perform(get("/api/public/customer-visit-links/" + token + "/confirmed"))
                .andReturn());
    return body.has("state")
        ? body.get("state").asString() + "(" + body.get("items").size() + ")"
        : body.get("code").asString();
  }

  private void observe(String step) throws Exception {
    observed.add(step + "=" + coordinationStatus(f.coordinationId()) + "/" + view(customerToken));
  }

  private void observeReissued() throws Exception {
    customerToken = issueToken(f.cookie(), f.coordinationId());
    observe("새 고객 링크");
  }

  @ParameterizedTest
  @EnumSource(Revoked.class)
  void 철회된_방문의_시간이_지나면_배치가_남은_방문을_다시_확정으로_둔다(Revoked order) throws Exception {
    concludeAndRevoke(order);
    observe("철회");
    passed(first);
    expiryService.recoverPassedReschedules();
    observe("시간 경과");
    observeReissued();
    result(first, "{\"result\":\"NO_SHOW\"}");
    observe("불참 기록");

    assertThat(observed)
        .containsExactly(
            "철회=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "시간 경과=CONFIRMED/SUPERSEDED(0)",
            "새 고객 링크=CONFIRMED/VALID(3)",
            "불참 기록=CONFIRMED/VALID(3)");
  }

  @ParameterizedTest
  @EnumSource(Revoked.class)
  void 다른_방문이_아직_조건에_맞지_않으면_시간이_지나도_재조율로_남는다(Revoked order) throws Exception {
    concludeAndRevoke(order);
    conditionOfSecond(Map.of("windows", MORNINGS, "impactAcknowledged", "true"));
    passed(first);

    assertThat(expiryService.recoverPassedReschedules()).isZero();
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");

    conditionOfSecond(Map.of());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  private void passed(Visit visit) {
    scheduleVisit(itemOf(visit), Duration.ofHours(-2), 30);
    jdbcTemplate.update(
        "UPDATE visit_coordination SET reschedule_raised_at = now() - interval '3 hours' WHERE id"
            + " = ?",
        f.coordinationId());
  }

  @ParameterizedTest
  @EnumSource(Revoked.class)
  void 철회된_방문의_시간이_지난_뒤_취소해도_풀린다(Revoked order) throws Exception {
    concludeAndRevoke(order);
    scheduleVisit(itemOf(first), Duration.ofHours(-2), 30);
    observe("시간 경과");
    result(first, CANCELLED);
    observe("취소");
    observeReissued();

    assertThat(observed)
        .containsExactly(
            "시간 경과=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "취소=CONFIRMED/SUPERSEDED(0)",
            "새 고객 링크=CONFIRMED/VALID(2)");
  }

  private void concludeAndRevoke(Revoked order) throws Exception {
    if (order == Revoked.AFTER_ALL_CONFIRMED) {
      confirm(third);
      revokeFirst();
    } else {
      revokeFirst();
      confirm(third);
    }
  }

  private void changedRevokedCancelledRestored(Revoked order, boolean changeFirst)
      throws Exception {
    Map<String, String> mornings = Map.of("windows", MORNINGS, "impactAcknowledged", "true");
    if (order == Revoked.AFTER_ALL_CONFIRMED) {
      confirm(third);
    }
    if (changeFirst) {
      conditionOfSecond(mornings);
      revokeFirst();
    } else {
      revokeFirst();
      conditionOfSecond(mornings);
    }
    if (order == Revoked.BEFORE_LAST_CONFIRMED) {
      confirm(third);
    }
    observe("철회와 조건 변경");
    result(first, CANCELLED);
    observe("취소");
    conditionOfSecond(Map.of());
    observe("조건 원복");
  }

  @ParameterizedTest
  @CsvSource({
    "AFTER_ALL_CONFIRMED,false",
    "AFTER_ALL_CONFIRMED,true",
    "BEFORE_LAST_CONFIRMED,false",
    "BEFORE_LAST_CONFIRMED,true"
  })
  void 철회된_방문을_취소하고_조건을_되돌리면_풀린다(Revoked order, boolean changeFirst) throws Exception {
    changedRevokedCancelledRestored(order, changeFirst);
    observeReissued();

    assertThat(observed)
        .containsExactly(
            "철회와 조건 변경=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "취소=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "조건 원복=CONFIRMED/SUPERSEDED(0)",
            "새 고객 링크=CONFIRMED/VALID(2)");
  }
}
