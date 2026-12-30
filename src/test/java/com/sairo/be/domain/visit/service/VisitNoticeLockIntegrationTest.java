package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.entity.RequestNoticeType;
import com.sairo.be.domain.visit.repository.RequestNoticeWriter;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockProbe;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class VisitNoticeLockIntegrationTest extends VisitOutcomeTestBase {

  private static final String COORDINATION = "visit_coordination";

  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private VisitRequestExpiryService expiryService;
  @Autowired private RequestNoticeWriter noticeWriter;
  @MockitoSpyBean private VisitCoordinationHandover handover;

  private final ExecutorService pool = Executors.newSingleThreadExecutor();
  private LockProbe probe;

  private record Other(
      RequestFixture base, TestData.Staff manager, long coordinationId, long requestId) {

    long officeId() {
      return base.owner().office().getId();
    }

    long ownerId() {
      return base.owner().membership().getId();
    }

    long managerId() {
      return manager.membership().getId();
    }
  }

  @BeforeEach
  void setUpProbe() {
    probe = new LockProbe(jdbcTemplate, transactionManager);
  }

  @AfterEach
  void stop() {
    pool.shutdownNow();
  }

  private Other other(RequestFixture owner, boolean revoked, String status, String start)
      throws Exception {
    RequestFixture base = requestFixture();
    TestData.Staff manager = staffIn(base.owner().office(), OfficeMembershipRole.AGENT);
    long propertyOffice = owner.owner().office().getId();
    long ownerId = owner.owner().membership().getId();
    long candidate =
        insertCoordinationWithCandidate(
            base.ref(), base.customer(), owner.propertyId(), propertyOffice, "APPLYING");
    long coordinationId = coordinationOfCandidate(candidate);
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        manager.membership().getId(),
        coordinationId);
    long grantId =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_property_apply_grant (approval_id, property_id, owner_office_id,"
                + " grantee_office_id, granted_by_membership_id"
                + (revoked
                    ? ", revoked_at, revoke_source, revoke_reason, revoked_by_membership_id)"
                        + " SELECT a, p, o, g, m, now(), 'OFFICE', '회수', m"
                    : ") SELECT a, p, o, g, m")
                + " FROM (VALUES (?::bigint, ?::bigint, ?::bigint, ?::bigint, ?::bigint)) v (a, p,"
                + " o, g, m) RETURNING id",
            Long.class,
            owner.approvalId(),
            owner.propertyId(),
            propertyOffice,
            base.owner().office().getId(),
            ownerId);
    long requestId =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_request (condition_id, approval_id, property_id,"
                + " applicant_office_id, applicant_membership_id, coordination_id,"
                + " candidate_property_id, requested_start_at, requested_end_at,"
                + " expected_duration_minutes, status, property_office_id, access_grant_id,"
                + " closed_at) VALUES (?, ?, ?, ?, ?, ?, ?, "
                + start
                + ", "
                + start
                + " + interval '30 minutes', 30, ?, ?, ?, "
                + ("PENDING".equals(status) ? "NULL" : "now()")
                + ") RETURNING id",
            Long.class,
            activeConditionId(owner.approvalId()),
            owner.approvalId(),
            owner.propertyId(),
            base.ref().officeId(),
            base.ref().membershipId(),
            coordinationId,
            candidate,
            status,
            propertyOffice,
            grantId);
    return new Other(base, manager, coordinationId, requestId);
  }

  private Other withRevokedGrant() throws Exception {
    return other(requestFixture(), true, "PENDING", "now() + interval '3 days'");
  }

  private Other timeClosedBy(SelectionFixture s) throws Exception {
    return other(
        s.base(), false, "TIME_CLOSED", "TIMESTAMPTZ '" + at(visitDay(), "10:00").toString() + "'");
  }

  private <R> R leavingWhile(TestData.Staff staff, Callable<R> running) throws Exception {
    AtomicReference<Future<R>> started = new AtomicReference<>();
    doAnswer(
            call -> {
              Future<R> submitted = pool.submit(running);
              started.set(submitted);
              assertThat(probe.waitsForUs(submitted)).isTrue();
              return call.callRealMethod();
            })
        .when(handover)
        .handOver(anyLong(), anyLong(), anyLong(), any());
    mockMvc
        .perform(jsonPostAs("/api/memberships/me/leave", "", cookieOf(staff)))
        .andExpect(status().isNoContent());
    return started.get().get(60, TimeUnit.SECONDS);
  }

  private void changeManager(Other other, TestData.Staff next) throws Exception {
    mockMvc
        .perform(
            jsonPatchAs(
                coordinationUrl(other.coordinationId()) + "/manager",
                "{\"managerMembershipId\":" + next.membership().getId() + "}",
                other.base().cookie(),
                coordinationVersion(other.coordinationId())))
        .andExpect(status().isOk());
  }

  private ResultActions cancelItem(SelectionFixture s, long version) throws Exception {
    return patchResultAsScheduled(
        s.base().cookie(),
        scheduledItem(s.coordinationId()),
        "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}",
        version);
  }

  private List<Map<String, Object>> notices(long requestId) {
    return jdbcTemplate.queryForList(
        "SELECT notice_type, recipient_membership_id FROM visit_request_notice WHERE request_id ="
            + " ?",
        requestId);
  }

  private static Map<String, Object> notice(String type, long recipient) {
    return Map.of("notice_type", type, "recipient_membership_id", recipient);
  }

  private long managerOf(long coordinationId) {
    return count(
        "SELECT manager_membership_id FROM visit_coordination WHERE id = ?", coordinationId);
  }

  @Test
  void 담당자가_나가는_동안_신청이_만료되면_서로_막지_않고_남은_사람에게_알린다() throws Exception {
    Other other = withRevokedGrant();

    int expired = leavingWhile(other.manager(), expiryService::expireOverdue);

    assertThat(expired).isEqualTo(1);
    assertThat(requestStatus(other.requestId())).isEqualTo("EXPIRED");
    assertThat(managerOf(other.coordinationId())).isEqualTo(other.ownerId());
    assertThat(notices(other.requestId()))
        .containsExactly(notice("GRANT_REVOKED", other.ownerId()));
  }

  @Test
  void 만료는_구성원_변경을_기다리는_동안_조율을_잡지_않는다() throws Exception {
    Other other = withRevokedGrant();

    int expired =
        probe.waiting(
            () ->
                jdbcTemplate.queryForList(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text",
                    String.class,
                    "office-members:" + other.officeId()),
            expiryService::expireOverdue,
            () -> probe.requireFree(COORDINATION, other.coordinationId()));

    assertThat(expired).isEqualTo(1);
  }

  @Test
  void 담당자를_바꾸는_중에_신청이_만료되면_바뀐_담당자에게_알린다() throws Exception {
    Other other = withRevokedGrant();
    TestData.Staff next = staffIn(other.base().owner().office(), OfficeMembershipRole.AGENT);

    int expired =
        probe.waiting(() -> changeManager(other, next), expiryService::expireOverdue, () -> {});

    assertThat(expired).isEqualTo(1);
    assertThat(notices(other.requestId()))
        .containsExactlyInAnyOrder(
            notice("GRANT_REVOKED", other.ownerId()),
            notice("GRANT_REVOKED", next.membership().getId()));
  }

  @Test
  void 다른_사무소가_담당자를_바꾸는_중에_방문을_취소하면_빈자리_알림은_바뀐_담당자에게_간다() throws Exception {
    SelectionFixture s = confirmed();
    Other other = timeClosedBy(s);
    TestData.Staff next = staffIn(other.base().owner().office(), OfficeMembershipRole.AGENT);
    long version = coordinationVersion(s.coordinationId());

    probe
        .waiting(() -> changeManager(other, next), () -> cancelItem(s, version), () -> {})
        .andExpect(status().isOk());

    assertThat(notices(other.requestId()))
        .containsExactlyInAnyOrder(
            notice("SLOT_REOPENED", other.ownerId()),
            notice("SLOT_REOPENED", next.membership().getId()));
  }

  @Test
  void 다른_사무소가_담당자를_바꾸는_중에_조율을_취소해도_빈자리_알림은_바뀐_담당자에게_간다() throws Exception {
    SelectionFixture s = confirmed();
    Other other = timeClosedBy(s);
    TestData.Staff next = staffIn(other.base().owner().office(), OfficeMembershipRole.AGENT);

    probe
        .waiting(
            () -> changeManager(other, next),
            () -> cancel(s.base().cookie(), s.coordinationId(), "{}"),
            () -> {})
        .andExpect(status().isOk());

    assertThat(notices(other.requestId()))
        .containsExactlyInAnyOrder(
            notice("SLOT_REOPENED", other.ownerId()),
            notice("SLOT_REOPENED", next.membership().getId()));
  }

  @Test
  void 다른_사무소_담당자가_나가는_동안_방문을_취소하면_빈자리_알림은_남은_사람에게만_간다() throws Exception {
    SelectionFixture s = confirmed();
    Other other = timeClosedBy(s);
    long version = coordinationVersion(s.coordinationId());

    leavingWhile(other.manager(), () -> cancelItem(s, version)).andExpect(status().isOk());

    assertThat(managerOf(other.coordinationId())).isEqualTo(other.ownerId());
    assertThat(notices(other.requestId()))
        .containsExactly(notice("SLOT_REOPENED", other.ownerId()));
  }

  @Test
  void 방문을_취소하면_빈자리를_알릴_다른_사무소의_조율까지_번호순으로_잠근다() throws Exception {
    SelectionFixture s = confirmed();
    Other other = timeClosedBy(s);
    long version = coordinationVersion(s.coordinationId());
    assertThat(s.coordinationId()).isLessThan(other.coordinationId());

    probe
        .waiting(
            () -> probe.lockRow(COORDINATION, s.coordinationId()),
            () -> cancelItem(s, version),
            () -> probe.requireFree(COORDINATION, other.coordinationId()))
        .andExpect(status().isOk());

    assertThat(notices(other.requestId()))
        .containsExactlyInAnyOrder(
            notice("SLOT_REOPENED", other.ownerId()), notice("SLOT_REOPENED", other.managerId()));
  }

  @Test
  void 담당자를_바꾸는_중에_조건이_바뀌면_영향_알림은_바뀐_담당자에게_간다() throws Exception {
    SelectionFixture s = selectionFixture();
    RequestFixture f = s.base();
    TestData.Staff manager = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    TestData.Staff applicant = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    TestData.Staff next = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    SecondRequest visit =
        secondRequest(f.signedIn(cookieOf(manager)), cookieOf(applicant), "11:00", "11:30", 9, 17);
    selectNow(s.token(), visit.requestId()).andExpect(status().isOk());
    Other target = new Other(f, manager, visit.coordinationId(), visit.requestId());
    String url = approvalsUrl(f.propertyId()) + "/" + f.approvalId() + "/approver-conditions/proxy";
    String body =
        conditionJson(
            true,
            Map.of(
                "impactAcknowledged",
                "true",
                "dateRules",
                "[{\"ruleDate\":\""
                    + visitDay()
                    + "\",\"singleVisitMaxMinutes\":{\"kind\":\"VALUE\",\"value\":10}}]"));

    probe
        .waiting(
            () -> changeManager(target, next),
            () -> mockMvc.perform(jsonPutAs(url, body, f.cookie(), null)),
            () -> {})
        .andExpect(status().isConflict());
    mockMvc.perform(jsonPutAs(url, body, f.cookie(), null)).andExpect(status().isOk());

    assertThat(notices(visit.requestId()))
        .contains(
            notice("CONDITION_CHANGE_IMPACT", applicant.membership().getId()),
            notice("CONDITION_CHANGE_IMPACT", next.membership().getId()))
        .doesNotContain(notice("CONDITION_CHANGE_IMPACT", manager.membership().getId()));
  }

  @Test
  void 잠그지_않은_조율이_바뀌는_중이면_옛_담당자에게_보내지_않고_충돌로_끝낸다() throws Exception {
    SelectionFixture s = confirmed();
    Other other = timeClosedBy(s);
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);

    transactions.executeWithoutResult(
        tx -> {
          probe.lockRow(COORDINATION, other.coordinationId());
          Future<?> recording =
              pool.submit(
                  () ->
                      new TransactionTemplate(transactionManager)
                          .executeWithoutResult(
                              own ->
                                  noticeWriter.record(
                                      other.requestId(),
                                      RequestNoticeType.SLOT_REOPENED,
                                      Instant.now())));
          assertThatThrownBy(() -> recording.get(30, TimeUnit.SECONDS))
              .hasCauseInstanceOf(BusinessException.class);
        });

    assertThat(notices(other.requestId())).isEmpty();
  }
}
