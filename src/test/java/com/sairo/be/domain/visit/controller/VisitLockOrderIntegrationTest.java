package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.ScheduleLockKeys;
import com.sairo.be.domain.visit.service.VisitRequestExpiryProcessor;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.LockConflicts;
import com.sairo.be.global.support.LockWaitLimit;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockProbe;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class VisitLockOrderIntegrationTest extends VisitOutcomeTestBase {

  private static final String COORDINATION = "visit_coordination";
  private static final String APPROVAL = "property_access_approval";

  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AdvisoryLock advisoryLock;
  @Autowired private OfficeMembershipLock officeLock;
  @Autowired private LockWaitLimit waitLimit;
  @Autowired private VisitRequestExpiryProcessor expiryProcessor;

  private LockProbe probe;

  @BeforeEach
  void setUpProbe() {
    probe = new LockProbe(jdbcTemplate, transactionManager);
  }

  private long agentOf(RequestFixture f) {
    return staffIn(f.owner().office(), OfficeMembershipRole.AGENT).membership().getId();
  }

  private void manager(long coordinationId, long membershipId) {
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        membershipId,
        coordinationId);
  }

  private ResultActions revoke(RequestFixture f, long version) throws Exception {
    return postVersioned(
        coordinationUrl(f.coordinationId()) + "/access-revocations",
        "{\"approvalId\":"
            + f.approvalId()
            + ",\"revokedAt\":\""
            + minutesAgo(1)
            + "\",\"revocationReason\":\"점유자 요청\"}",
        f.cookie(),
        version);
  }

  private ResultActions merge(RequestFixture f, long primary, long merged) throws Exception {
    return postVersioned(
        "/api/customers/merge",
        "{\"primaryCustomerId\":"
            + primary
            + ",\"mergedCustomerId\":"
            + merged
            + ",\"conflictResolutionNote\":\"중복 등록\",\"mergedCustomerVersion\":1}",
        f.cookie(),
        1);
  }

  private long duplicateVisitingAtTheSameTime(RequestFixture f) throws Exception {
    long office = f.owner().office().getId();
    long duplicate = insertCustomer(office, f.owner().membership().getId(), "이수요 중복");
    long other =
        createCoordination(
                f.cookie(), duplicate, null, today(), today().plusDays(10), newProperty(f.cookie()))
            .get("coordinationId")
            .longValue();
    manager(other, agentOf(f));
    long candidate =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?", Long.class, other);
    insertBusyItem(other, candidate, office, visitDay(), "10:00", "11:00", null);
    return duplicate;
  }

  @Test
  void 철회는_승인을_기다리는_동안_조율을_잡지_않는다() throws Exception {
    RequestFixture f = confirmed().base();
    long version = coordinationVersion(f.coordinationId());

    probe
        .waiting(
            () -> probe.lockRow(APPROVAL, f.approvalId()),
            () -> revoke(f, version),
            () -> probe.requireFree(COORDINATION, f.coordinationId()))
        .andExpect(status().isOk());

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
  }

  @Test
  void 선택은_마감할_조율의_담당자까지_모두_얻은_뒤에_조율을_잠근다() throws Exception {
    RequestFixture f = requestFixture();
    long pending = submit(f);
    SecondRequest later = secondRequest(f, f.cookie(), "10:00", "10:30", 9, 12);
    long agent = agentOf(f);
    manager(f.coordinationId(), agent);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    probe
        .waiting(
            () ->
                advisoryLock.lockForTransaction(
                    ScheduleLockKeys.manager(f.owner().office().getId(), agent)),
            () -> selectNow(token, later.requestId()),
            () -> {
              probe.requireFree(COORDINATION, f.coordinationId());
              probe.requireFree(COORDINATION, later.coordinationId());
            })
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(requestStatus(pending)).isEqualTo("TIME_CLOSED");
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("FINAL_CONFIRMATION_REQUIRED");
  }

  @Test
  void 선택은_조율을_번호_순서로_잠근다() throws Exception {
    RequestFixture f = requestFixture();
    submit(f);
    SecondRequest later = secondRequest(f, f.cookie(), "10:00", "10:30", 9, 12);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    probe
        .waiting(
            () -> probe.lockRow(COORDINATION, f.coordinationId()),
            () -> selectNow(token, later.requestId()),
            () -> probe.requireFree(COORDINATION, later.coordinationId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
  }

  @Test
  void 구성원_인계가_끝나기를_기다리는_선택과_결과_기록은_아무_행도_잡지_않는다() throws Exception {
    TwoVisits visits = twoConfirmed();
    RequestFixture f = visits.base();
    long version = coordinationVersion(f.coordinationId());
    probe
        .waiting(
            () -> officeLock.lockExclusive(f.owner().office().getId()),
            () ->
                patchResultAsScheduled(
                    f.cookie(),
                    visits.secondItemId(),
                    "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}",
                    version),
            () -> probe.requireFree(COORDINATION, f.coordinationId()))
        .andExpect(status().isOk());

    RequestFixture g = requestFixture();
    long request = submit(g);
    String token = issueApproverToken(g.cookie(), g.propertyId(), g.approvalId());
    probe
        .waiting(
            () -> officeLock.lockExclusive(g.owner().office().getId()),
            () -> selectNow(token, request),
            () -> {
              probe.requireFree(APPROVAL, g.approvalId());
              probe.requireFree(COORDINATION, g.coordinationId());
            })
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
  }

  @Test
  void 담당자가_달라도_확정_중인_고객의_병합은_기다렸다가_겹침을_본다() throws Exception {
    RequestFixture f = requestFixture();
    long request = submit(f);
    long duplicate = duplicateVisitingAtTheSameTime(f);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    ResultActions merged =
        probe.waiting(
            () ->
                selectNow(token, request).andExpect(jsonPath("$.requestStatus").value("CONFIRMED")),
            () -> merge(f, f.customer(), duplicate),
            () -> {});

    assertError(merged, ErrorCode.SCHEDULE_CONFLICT);
  }

  @Test
  void 담당자가_달라도_병합이_먼저면_확정은_합쳐진_고객의_겹침을_본다() throws Exception {
    RequestFixture f = requestFixture();
    long request = submit(f);
    long duplicate = duplicateVisitingAtTheSameTime(f);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    probe
        .waiting(
            () -> merge(f, duplicate, f.customer()).andExpect(status().isOk()),
            () -> selectNow(token, request),
            () -> {})
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("REVALIDATION_FAILED"));
  }

  @Test
  void 쉰_번_넘게_이어진_병합도_최종_고객의_겹침을_본다() throws Exception {
    RequestFixture f = requestFixture();
    long request = submit(f);
    long last = duplicateVisitingAtTheSameTime(f);
    long owner = f.owner().membership().getId();
    long merged = f.customer();
    for (int i = 0; i < 50; i++) {
      long next = insertCustomer(f.owner().office().getId(), owner, "이수요 " + i);
      recordMerge(next, merged, owner);
      merged = next;
    }
    recordMerge(last, merged, owner);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    selectNow(token, request)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("REVALIDATION_FAILED"));
  }

  private void recordMerge(long primary, long merged, long membershipId) {
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary,
        merged,
        membershipId);
  }

  @Test
  void 잠금을_기다리는_사이_담당자가_바뀌면_철회는_충돌로_응답한다() throws Exception {
    RequestFixture f = confirmed().base();
    long office = f.owner().office().getId();
    long agent = agentOf(f);
    long version = coordinationVersion(f.coordinationId());

    ResultActions revoked =
        probe.waiting(
            () ->
                advisoryLock.lockForTransaction(
                    ScheduleLockKeys.manager(office, f.owner().membership().getId())),
            () -> revoke(f, version),
            () -> manager(f.coordinationId(), agent));

    assertError(revoked, ErrorCode.VERSION_CONFLICT);
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 잠금을_정한_시간_안에_얻지_못하면_아무것도_바꾸지_않고_충돌로_응답한다() throws Exception {
    RequestFixture f = confirmed().base();
    long version = coordinationVersion(f.coordinationId());
    assertError(
        probe.holding(() -> probe.lockRow(APPROVAL, f.approvalId()), () -> revoke(f, version)),
        ErrorCode.VERSION_CONFLICT);
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
    revoke(f, version).andExpect(status().isOk());
  }

  @Test
  void 여러_잠금을_차례로_기다려도_마감_시각은_하나이고_지난_뒤에는_시도하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    TransactionTemplate tx = new TransactionTemplate(transactionManager);
    LockWaitLimit.Attempts started = waitLimit.start();
    Thread.sleep(2_100);

    assertThatThrownBy(
            () ->
                tx.executeWithoutResult(
                    status -> {
                      waitLimit.join(started);
                      waitLimit.within(
                          () -> {
                            probe.requireFree(COORDINATION, f.coordinationId());
                            return true;
                          });
                    }))
        .isInstanceOfSatisfying(
            BusinessException.class,
            failed -> assertThat(failed.getErrorCode()).isEqualTo(ErrorCode.VERSION_CONFLICT));

    tx.executeWithoutResult(
        status -> {
          LockWaitLimit.Attempts outer = waitLimit.attempts();
          assertThat(waitLimit.attempts()).isSameAs(outer);
          TransactionTemplate separate = new TransactionTemplate(transactionManager);
          separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
          separate.executeWithoutResult(
              inner -> assertThat(waitLimit.attempts()).isNotSameAs(outer));
          assertThat(waitLimit.attempts()).isSameAs(outer);
        });
  }

  @Test
  void 허용이_없는_매물의_보관도_매물을_정한_시간까지만_기다린다() throws Exception {
    RequestFixture f = requestFixture();
    long plain = newProperty(f.cookie());

    assertError(
        probe.holding(() -> probe.lockRow("property", plain), () -> archive(f, plain)),
        ErrorCode.VERSION_CONFLICT);

    archive(f, plain).andExpect(status().isNoContent());
  }

  private void requireOldOrderUnbroken(RequestFixture f, Callable<ResultActions> request)
      throws Exception {
    assertError(
        probe.waiting(
            () -> {
              jdbcTemplate.execute("SET LOCAL deadlock_timeout = '100ms'");
              probe.lockRow(COORDINATION, f.coordinationId());
            },
            request,
            () -> probe.lockRow(APPROVAL, f.approvalId())),
        ErrorCode.VERSION_CONFLICT);
  }

  @Test
  void 조율을_먼저_잡고_승인을_기다리는_옛_서버와_교착되지_않고_충돌로_응답한다() throws Exception {
    SelectionFixture visited = confirmed();
    RequestFixture f = visited.base();
    long version = coordinationVersion(f.coordinationId());
    requireOldOrderUnbroken(f, () -> revoke(f, version));
    requireOldOrderUnbroken(
        f,
        () ->
            mockMvc.perform(
                jsonPutAs(conditionsUrl(visited.token()), conditionJson(false), null, null)));
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");

    RequestFixture g = requestFixture();
    requireOldOrderUnbroken(
        g,
        () ->
            mockMvc.perform(jsonPostAs(requestUrl(g.coordinationId()), validBody(g), g.cookie())));
    long request = submit(g);
    String token = issueApproverToken(g.cookie(), g.propertyId(), g.approvalId());
    requireOldOrderUnbroken(g, () -> selectNow(token, request));
    assertThat(requestStatus(request)).isEqualTo("PENDING");
  }

  @Test
  void 잠금을_얻은_뒤에는_대기_상한을_원래_값으로_돌린다() {
    String after =
        new TransactionTemplate(transactionManager)
            .execute(
                tx -> {
                  jdbcTemplate.execute("SET LOCAL lock_timeout = '17s'");
                  String inside = waitLimit.within(this::lockTimeout);
                  assertThat(inside).isNotEqualTo("17s");
                  return lockTimeout();
                });
    assertThat(after).isEqualTo("17s");
  }

  private String lockTimeout() {
    return jdbcTemplate.queryForObject("SELECT current_setting('lock_timeout')", String.class);
  }

  @Test
  void 고객_응답도_조율을_정한_시간_안에_얻지_못하면_아무것도_바꾸지_않고_충돌로_응답한다() throws Exception {
    RequestFixture f = requestFixture();
    String token = reissueCustomerToken(f.cookie(), f.coordinationId());
    long slots = count("SELECT count(*) FROM visit_customer_time_slot");

    assertError(
        probe.holding(
            () -> probe.lockRow(COORDINATION, f.coordinationId()),
            () ->
                mockMvc.perform(
                    jsonPostAs(
                        "/api/public/customer-visit-links/" + token + "/available-times",
                        "{\"timeSlots\":[{\"startsAt\":\""
                            + visitDay()
                            + "T11:00:00+09:00\",\"endsAt\":\""
                            + visitDay()
                            + "T12:00:00+09:00\"}],\"acknowledgedNoticeVersion\":\""
                            + NOTICE_VERSION
                            + "\","
                            + CONSENT_FIELD
                            + "}",
                        null))),
        ErrorCode.VERSION_CONFLICT);

    assertThat(count("SELECT count(*) FROM visit_customer_time_slot")).isEqualTo(slots);
  }

  @Test
  void 신청_만료도_조율을_정한_시간까지만_기다린다() throws Exception {
    RequestFixture f = requestFixture();
    long request = submit(f);

    assertThatThrownBy(
            () ->
                probe.holding(
                    () -> probe.lockRow(COORDINATION, f.coordinationId()),
                    () -> expiryProcessor.expire(request, f.coordinationId())))
        .matches(LockConflicts::isLockConflict);

    assertThat(requestStatus(request)).isEqualTo("PENDING");
  }

  private ResultActions create(RequestFixture f, Long... properties) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/visit-coordinations",
            createBody(f.customer(), null, today(), today().plusDays(10), List.of(properties)),
            f.cookie()));
  }

  @Test
  void 방문_생성은_후보_매물을_번호_순서로_잡고_보낸_순서대로_저장한다() throws Exception {
    RequestFixture f = requestFixture();
    long low = newProperty(f.cookie());
    long high = newProperty(f.cookie());

    probe
        .waiting(
            () -> probe.lockRow("property", low),
            () -> create(f, high, low),
            () -> probe.requireFree("property", high))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.candidateProperties[0].propertyId").value(high))
        .andExpect(jsonPath("$.candidateProperties[1].propertyId").value(low));
  }

  @Test
  void 방문_생성과_후보_추가는_기다리는_사이_보관된_매물을_담지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long created = newProperty(f.cookie());
    long added = newProperty(f.cookie());
    long before = count("SELECT count(*) FROM visit_coordination");

    assertError(
        probe.waiting(
            () -> archive(f, created).andExpect(status().isNoContent()),
            () -> create(f, created),
            () -> {}),
        ErrorCode.CANDIDATE_NOT_ALLOWED);
    assertThat(count("SELECT count(*) FROM visit_coordination")).isEqualTo(before);

    long coordination =
        createCoordination(
                f.cookie(), f.customer(), null, today(), today().plusDays(10), f.propertyId())
            .get("coordinationId")
            .longValue();
    assertError(
        probe.waiting(
            () -> archive(f, added).andExpect(status().isNoContent()),
            () ->
                mockMvc.perform(
                    jsonPostAs(
                        coordinationUrl(coordination) + "/candidate-properties",
                        "{\"propertyId\":" + added + "}",
                        f.cookie())),
            () -> {}),
        ErrorCode.CANDIDATE_NOT_ALLOWED);
  }

  private ResultActions archive(RequestFixture f, long propertyId) throws Exception {
    return mockMvc.perform(deleteAs("/api/properties/" + propertyId, f.cookie()));
  }

  @Test
  void 병합과_매물_보관도_잠금을_정한_시간_안에_얻지_못하면_충돌로_응답한다() throws Exception {
    RequestFixture f = requestFixture();
    long office = f.owner().office().getId();
    long duplicate = insertCustomer(office, f.owner().membership().getId(), "이수요 중복");
    assertError(
        probe.holding(
            () -> advisoryLock.lockForTransaction(ScheduleLockKeys.customer(office, f.customer())),
            () -> merge(f, f.customer(), duplicate)),
        ErrorCode.VERSION_CONFLICT);

    assertError(
        probe.holding(
            () -> officeLock.lockExclusive(office),
            () -> mockMvc.perform(deleteAs("/api/properties/" + f.propertyId(), f.cookie()))),
        ErrorCode.VERSION_CONFLICT);
  }

  @Test
  void 철회_재요청이_담당자를_기다리는_동안에도_다른_조율이_그_승인을_근거로_적을_수_있다() throws Exception {
    RequestFixture f = confirmed().base();
    revoke(f, coordinationVersion(f.coordinationId())).andExpect(status().isOk());
    long version = coordinationVersion(f.coordinationId());

    probe
        .waiting(
            () ->
                advisoryLock.lockForTransaction(
                    ScheduleLockKeys.manager(
                        f.owner().office().getId(), f.owner().membership().getId())),
            () -> revoke(f, version),
            () -> probe.requireReferable(APPROVAL, f.approvalId()))
        .andExpect(status().isOk());
  }

  @Test
  void 조율_행을_기다리는_동안에도_먼저_잠근_조율을_가리키는_행은_넣을_수_있다() throws Exception {
    RequestFixture f = requestFixture();
    submit(f);
    SecondRequest later = secondRequest(f, f.cookie(), "10:00", "10:30", 9, 12);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    probe
        .waiting(
            () -> probe.lockRow(COORDINATION, later.coordinationId()),
            () -> selectNow(token, later.requestId()),
            () -> probe.requireReferable(COORDINATION, f.coordinationId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
  }

  @Test
  void 담당자로_정하려던_직원이_기다리는_사이_정지되면_담당자로_정하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long agent = agentOf(f);
    long version = coordinationVersion(f.coordinationId());

    probe
        .waiting(
            () -> {
              officeLock.lockExclusive(f.owner().office().getId());
              jdbcTemplate.update(
                  "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now(),"
                      + " suspension_reason = '정지' WHERE id = ?",
                  agent);
            },
            () ->
                mockMvc.perform(
                    jsonPatchAs(
                        coordinationUrl(f.coordinationId()) + "/manager",
                        "{\"managerMembershipId\":" + agent + "}",
                        f.cookie(),
                        version)),
            () -> {})
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].field").value("managerMembershipId"));

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT manager_membership_id FROM visit_coordination WHERE id = ?",
                Long.class,
                f.coordinationId()))
        .isEqualTo(f.owner().membership().getId());
  }
}
