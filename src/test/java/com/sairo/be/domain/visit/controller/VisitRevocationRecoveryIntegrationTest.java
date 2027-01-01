package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.repository.VisitLockRepository;
import com.sairo.be.domain.visit.repository.VisitRequestReadRepository;
import com.sairo.be.domain.visit.service.VisitRequestExpiryProcessor;
import com.sairo.be.domain.visit.service.VisitRequestExpiryService;
import com.sairo.be.domain.visit.service.VisitRescheduleRecovery;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.visit.reschedule-recovery.enabled=true")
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
  @Autowired private VisitRequestReadRepository readRepository;
  @Autowired private VisitRequestExpiryProcessor processor;
  @Autowired private VisitLockRepository lockRepository;
  @Autowired private VisitRescheduleRecovery rescheduleRecovery;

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

  private long passedReschedule() throws Exception {
    concludeAndRevoke(Revoked.AFTER_ALL_CONFIRMED);
    passed(first);
    return f.coordinationId();
  }

  @Test
  void 정한_시간이_되면_멈추고_다음_실행에서_이어서_한다() throws Exception {
    long earlier = passedReschedule();
    setUpVisits();
    long later = passedReschedule();
    VisitRequestExpiryService limited =
        new VisitRequestExpiryService(
            readRepository,
            processor,
            lockRepository,
            rescheduleRecovery,
            Clock.systemUTC(),
            Duration.ZERO);

    assertThat(limited.recoverPassedReschedules()).isEqualTo(1);
    assertThat(coordinationStatus(earlier)).isEqualTo("CONFIRMED");
    assertThat(coordinationStatus(later)).isEqualTo("RESCHEDULE_REQUIRED");

    assertThat(limited.recoverPassedReschedules()).isEqualTo(1);
    assertThat(coordinationStatus(later)).isEqualTo("CONFIRMED");
    assertThat(limited.recoverPassedReschedules()).isZero();
  }

  enum Recovery {
    CONDITION_RESTORED,
    TIME_PASSED
  }

  enum Conflict {
    MANAGER_OVERLAP,
    MANAGER_TRAVEL,
    CUSTOMER_OVERLAP,
    CUSTOMER_TIME
  }

  @ParameterizedTest
  @CsvSource({
    "CONDITION_RESTORED,MANAGER_OVERLAP",
    "CONDITION_RESTORED,MANAGER_TRAVEL",
    "CONDITION_RESTORED,CUSTOMER_OVERLAP",
    "CONDITION_RESTORED,CUSTOMER_TIME",
    "TIME_PASSED,MANAGER_OVERLAP",
    "TIME_PASSED,MANAGER_TRAVEL",
    "TIME_PASSED,CUSTOMER_OVERLAP",
    "TIME_PASSED,CUSTOMER_TIME"
  })
  void 처음_확정할_때의_검사를_다시_통과하지_못하면_재조율로_두고_지금_담당자에게_알린다(Recovery recovery, Conflict conflict)
      throws Exception {
    confirm(third);
    if (recovery == Recovery.TIME_PASSED) {
      revokeFirst();
      customerToken = issueToken(f.cookie(), f.coordinationId());
      customerTimes("10:00", "16:00");
      passed(first);
    } else {
      conditionOfSecond(Map.of("windows", MORNINGS, "impactAcknowledged", "true"));
    }
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    long manager = collide(conflict);

    recover(recovery);
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    long told = noticesOf(manager);
    assertThat(told).isPositive();
    recover(recovery);
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    assertThat(noticesOf(manager)).isEqualTo(told);

    if (conflict == Conflict.CUSTOMER_TIME) {
      customerTimes("10:00", "16:00");
    } else {
      jdbcTemplate.update(
          "DELETE FROM visit_schedule_item WHERE coordination_id <> ?", f.coordinationId());
    }
    recover(recovery);
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 지금_담당자에게_복구_실패를_알린_뒤에도_조건_변경은_신청자에게_알린다() throws Exception {
    confirm(third);
    revokeFirst();
    passed(first);
    long agent = collide(Conflict.MANAGER_OVERLAP);
    long applicant = f.owner().membership().getId();
    assertThat(expiryService.recoverPassedReschedules()).isZero();
    assertThat(noticesOf(second, agent)).isEqualTo(1);
    assertThat(noticesOf(second, applicant)).isZero();

    conditionOfSecond(Map.of("windows", MORNINGS, "impactAcknowledged", "true"));

    assertThat(noticesOf(second, applicant)).isEqualTo(1);
    assertThat(noticesOf(second, agent)).isEqualTo(1);
  }

  @Test
  void 재조율을_알린_알림을_읽은_뒤에는_같은_재조율의_복구_실패를_다시_알리지_않는다() throws Exception {
    confirm(third);
    conditionOfSecond(Map.of("windows", MORNINGS, "impactAcknowledged", "true"));
    passed(first);
    long applicant = f.owner().membership().getId();
    assertThat(
            jdbcTemplate.update(
                "UPDATE visit_request_notice SET created_at = now() - interval '181 minutes',"
                    + " read_at = now() - interval '170 minutes' WHERE request_id = ? AND"
                    + " notice_type = 'CONDITION_CHANGE_IMPACT'",
                second.requestId()))
        .isEqualTo(1);

    assertThat(expiryService.recoverPassedReschedules()).isZero();

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    assertThat(noticesOf(second, applicant)).isEqualTo(1);
  }

  private long noticesOf(Visit visit, long membershipId) {
    return count(
        "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND recipient_membership_id"
            + " = ? AND notice_type = 'CONDITION_CHANGE_IMPACT'",
        visit.requestId(),
        membershipId);
  }

  private void recover(Recovery recovery) throws Exception {
    if (recovery == Recovery.TIME_PASSED) {
      expiryService.recoverPassedReschedules();
    } else {
      conditionOfSecond(Map.of());
    }
  }

  private long noticesOf(long membershipId) {
    return count(
        "SELECT count(*) FROM visit_request_notice WHERE recipient_membership_id = ? AND"
            + " notice_type = 'CONDITION_CHANGE_IMPACT'",
        membershipId);
  }

  private long collide(Conflict conflict) throws Exception {
    long owner = f.owner().membership().getId();
    long office = f.owner().office().getId();
    long agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT).membership().getId();
    switch (conflict) {
      case MANAGER_OVERLAP ->
          visitOf(insertCustomer(office, owner, "박다른"), agent, "14:10", "14:40", null);
      case MANAGER_TRAVEL ->
          visitOf(insertCustomer(office, owner, "박다른"), agent, "13:00", "13:30", "14:10");
      case CUSTOMER_OVERLAP -> visitOf(f.customer(), agent, "15:10", "15:40", null);
      case CUSTOMER_TIME -> customerTimes("10:00", "12:00");
    }
    if (conflict == Conflict.MANAGER_OVERLAP || conflict == Conflict.MANAGER_TRAVEL) {
      jdbcTemplate.update(
          "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
          agent,
          f.coordinationId());
      return agent;
    }
    return owner;
  }

  private void visitOf(long customer, long manager, String from, String to, String travelEnd)
      throws Exception {
    long other =
        createCoordination(
                f.cookie(), customer, null, today(), today().plusDays(10), newProperty(f.cookie()))
            .get("coordinationId")
            .longValue();
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?", manager, other);
    long candidate =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?", Long.class, other);
    insertBusyItem(other, candidate, f.owner().office().getId(), visitDay(), from, to, travelEnd);
  }

  private void customerTimes(String from, String to) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + customerToken + "/available-times",
                "{\"timeSlots\":[{\"startsAt\":\""
                    + visitDay()
                    + "T"
                    + from
                    + ":00+09:00\",\"endsAt\":\""
                    + visitDay()
                    + "T"
                    + to
                    + ":00+09:00\"}],\"acknowledgedNoticeVersion\":\""
                    + NOTICE_VERSION
                    + "\","
                    + CONSENT_FIELD
                    + "}",
                null))
        .andExpect(status().isOk());
  }
}
