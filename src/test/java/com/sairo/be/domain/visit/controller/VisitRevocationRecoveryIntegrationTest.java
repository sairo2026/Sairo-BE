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
    third = visit(c, "16:00", "16:30");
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
  @EnumSource(value = Revoked.class, names = "AFTER_ALL_CONFIRMED")
  void 철회된_방문의_시간이_지나도_남고_직원이_결과를_기록하면_풀린다(Revoked order) throws Exception {
    concludeAndRevoke(order);
    observe("철회");
    scheduleVisit(itemOf(first), Duration.ofHours(-2), 30);
    expiryService.expireOverdue();
    observe("시간 경과");
    result(first, "{\"result\":\"NO_SHOW\"}");
    observe("불참 기록");
    observeReissued();

    assertThat(observed)
        .containsExactly(
            "철회=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "시간 경과=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "불참 기록=CONFIRMED/SUPERSEDED(0)",
            "새 고객 링크=CONFIRMED/VALID(3)");
  }

  @ParameterizedTest
  @EnumSource(value = Revoked.class, names = "AFTER_ALL_CONFIRMED")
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

  private void requireStuck() {
    assertThat(observed)
        .containsExactly(
            "철회와 조건 변경=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "취소=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "조건 원복=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)");
    observed.clear();
  }

  @ParameterizedTest
  @EnumSource(value = Revoked.class, names = "AFTER_ALL_CONFIRMED")
  void 철회_뒤_조건을_바꿨다_되돌리면_남고_다음_방문_결과를_기록하면_풀린다(Revoked order) throws Exception {
    changedRevokedCancelledRestored(order, false);
    requireStuck();

    scheduleVisit(itemOf(second), Duration.ofHours(-2), 30);
    observe("정상 방문 시간 경과");
    result(second, completedBody(100));
    observe("정상 방문 완료");
    observeReissued();

    assertThat(observed)
        .containsExactly(
            "정상 방문 시간 경과=RESCHEDULE_REQUIRED/RESCHEDULE_REQUIRED(0)",
            "정상 방문 완료=CONFIRMED/SUPERSEDED(0)",
            "새 고객 링크=CONFIRMED/VALID(2)");
  }

  @ParameterizedTest
  @EnumSource(value = Revoked.class, names = "AFTER_ALL_CONFIRMED")
  void 조건을_바꾼_뒤_철회하고_되돌리면_남고_시간_변경을_확정하면_풀린다(Revoked order) throws Exception {
    changedRevokedCancelledRestored(order, true);
    requireStuck();

    long change = submitChange(f.cookie(), itemOf(second), "13:00", "13:30");
    selectNow(second.token(), change).andExpect(status().isOk());
    observe("시간 변경 확정");
    observeReissued();

    assertThat(observed)
        .containsExactly("시간 변경 확정=CONFIRMED/SUPERSEDED(0)", "새 고객 링크=CONFIRMED/VALID(2)");
  }
}
