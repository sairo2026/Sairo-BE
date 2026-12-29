package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.AuthFlowSupport.withCsrf;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.DeletionHoldService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.LockWaits.Lock;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class OpsFileRetentionIntegrationTest extends OpsConsoleTestBase {

  private static final String HOLD = "{\"reason\":\"정산 확인\",\"days\":30}";

  @Autowired private TransactionTemplate transaction;
  @MockitoSpyBean private DeletionHoldService holds;

  private Operator operator;
  private Cookie session;
  private long targetId;

  @BeforeEach
  void setUp() {
    operator = operator("김개인정보", OperatorRole.PRIVACY);
    session = sessionOf(operator);
    targetId = retentionTarget();
  }

  private long retentionTarget() {
    jdbcTemplate.update(
        "INSERT INTO legal_retention_rule (rule_code, data_group_label, retention_days,"
            + " anchor_event, basis_note, status, effective_from) VALUES"
            + " ('OFFICE_REGISTRATION_EVIDENCE', '시험', 30, 'CLOSED_AT', '시험', 'ASSUMPTION',"
            + " DATE '2000-01-01') ON CONFLICT DO NOTHING");
    long applicant = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()).getId();
    long registration =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation, rejection_reason,"
                + " reviewed_at) VALUES (?, 'REJECTED', 'INDIVIDUAL', '서울특별시 종로구', 'LIC-1',"
                + " '4000000001', '시험중개', '홍대표', '02-123-4567', '서울 종로구 1',"
                + " 'REPRESENTATIVE', '시험', now() - interval '40 days') RETURNING id",
            Long.class,
            applicant);
    return jdbcTemplate.queryForObject(
        "INSERT INTO stored_file_retention (target_type, target_id, rule_code, anchor_at, due_at)"
            + " VALUES ('REGISTRATION_EVIDENCE', ?, 'OFFICE_REGISTRATION_EVIDENCE', now() -"
            + " interval '40 days', now() - interval '10 days') RETURNING id",
        Long.class,
        registration);
  }

  private String path(String action) {
    return "/api/ops/file-retention/" + targetId + "/" + action;
  }

  private void holdDirectly(String reason) {
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET hold_until = now() + interval '30 days', hold_reason ="
            + " ?, hold_operator_id = ? WHERE id = ?",
        reason,
        operator.id(),
        targetId);
  }

  private String storedReason() {
    return jdbcTemplate.queryForObject(
        "SELECT hold_reason FROM stored_file_retention WHERE id = ?", String.class, targetId);
  }

  private List<Map<String, Object>> audits(String action) {
    return jdbcTemplate.queryForList(
        "SELECT operator_account_id, target_type, target_id, detail, created_at FROM"
            + " ops_audit_log WHERE action_type = ? ORDER BY id",
        action);
  }

  private String onlyDetail(String action) {
    assertThat(audits(action)).hasSize(1);
    return (String) audits(action).getFirst().get("detail");
  }

  @Test
  void 재인증하지_않은_세션은_보류하거나_해제할_수_없고_아무것도_바뀌지_않는다() throws Exception {
    assertError(post(path("hold"), HOLD, session), ErrorCode.STEP_UP_REQUIRED);
    assertThat(storedReason()).isNull();

    holdDirectly("분쟁");
    assertError(post(path("release"), "{}", session), ErrorCode.STEP_UP_REQUIRED);
    assertThat(storedReason()).isEqualTo("분쟁");
    assertThat(auditCount("FILE_RETENTION_HELD")).isZero();
    assertThat(auditCount("FILE_RETENTION_RELEASED")).isZero();
    assertThat(count("SELECT count(*) FROM stored_file_retention_event")).isZero();
  }

  @Test
  void 재인증이_만료된_세션도_막는다() throws Exception {
    expireStepUp(session);
    holdDirectly("분쟁");
    assertError(post(path("hold"), HOLD, session), ErrorCode.STEP_UP_REQUIRED);
    assertError(post(path("release"), "{}", session), ErrorCode.STEP_UP_REQUIRED);
    assertThat(storedReason()).isEqualTo("분쟁");
  }

  @Test
  void 기존_재인증_경로를_거친_같은_세션으로_보류와_해제가_된다() throws Exception {
    post("/api/ops/auth/step-up", "{\"otpCode\":\"" + otp(operator) + "\"}", session)
        .andExpect(status().isOk());

    post(path("hold"), HOLD, session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.holdReason").value("정산 확인"))
        .andExpect(jsonPath("$.holdUntil").exists());
    post(path("release"), "{\"reason\":\"  정산을 마침 \"}", session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.holdReason").isEmpty())
        .andExpect(jsonPath("$.holdUntil").isEmpty());

    for (String action : List.of("FILE_RETENTION_HELD", "FILE_RETENTION_RELEASED")) {
      assertThat(audits(action))
          .singleElement()
          .satisfies(
              row -> {
                assertThat(row)
                    .containsEntry("operator_account_id", operator.id())
                    .containsEntry("target_type", "FILE_RETENTION")
                    .containsEntry("target_id", targetId);
                assertThat(row.get("created_at")).isNotNull();
              });
    }
    long held = holdEvent();
    assertThat(onlyDetail("FILE_RETENTION_HELD"))
        .isEqualTo("보류 기록=" + held + "; days=30; 사유 있음(5자)");
    assertThat(onlyDetail("FILE_RETENTION_RELEASED")).isEqualTo("보류 기록=" + held + "; 사유 있음(6자)");
  }

  @Test
  void 사유_없이_부르던_해제도_그대로_되고_사유_없음으로_남긴다() throws Exception {
    stepUp(session);
    holdDirectly("분쟁");
    mockMvc
        .perform(withCsrf(MockMvcRequestBuilders.post(path("release")).cookie(session)))
        .andExpect(status().isOk());
    assertThat(onlyDetail("FILE_RETENTION_RELEASED")).isEqualTo("보류 기록=없음; 사유 없음");

    for (String body : List.of("{}", "{\"reason\":null}", "{\"reason\":\"   \"}")) {
      hold("분쟁", 30, null).andExpect(status().isOk());
      post(path("release"), body, session).andExpect(status().isOk());
      assertThat((String) audits("FILE_RETENTION_RELEASED").getLast().get("detail"))
          .isEqualTo("보류 기록=" + holdEvent() + "; 사유 없음");
    }
    assertThat(audits("FILE_RETENTION_RELEASED")).hasSize(4);
  }

  private long holdEvent() {
    return count("SELECT max(id) FROM stored_file_retention_event WHERE event_type = 'HELD'");
  }

  @Test
  void 보류를_다시_걸면_감사_기록에_새_보류와_이전_보류의_번호를_남긴다() throws Exception {
    stepUp(session);
    hold("처음 분쟁", 30, null).andExpect(status().isOk());
    long first = holdEvent();
    hold("정산 확인", 10, null).andExpect(status().isOk());

    assertThat(storedReason()).isEqualTo("정산 확인");
    assertThat((String) audits("FILE_RETENTION_HELD").getLast().get("detail"))
        .isEqualTo("보류 기록=" + holdEvent() + "; days=10; 사유 있음(5자); 이전 보류 기록=" + first);
  }

  @Test
  void 감사_기록에는_자유롭게_적은_사유가_어떤_모습으로도_남지_않는다() throws Exception {
    stepUp(session);
    String reason = "010-1234-5678/02-345-6789 김민수 자필 메모.pdf";
    hold(reason, 1, null).andExpect(status().isOk());
    assertThat(storedReason()).isEqualTo(reason);
    hold(reason, 2, null).andExpect(status().isOk());
    post(path("release"), "{\"reason\":\"" + reason + "\"}", session).andExpect(status().isOk());

    List<Map<String, Object>> rows = new ArrayList<>(audits("FILE_RETENTION_HELD"));
    rows.addAll(audits("FILE_RETENTION_RELEASED"));
    assertThat(rows)
        .hasSize(3)
        .allSatisfy(
            row ->
                assertThat((String) row.get("detail"))
                    .matches(
                        "보류 기록=\\d+; (days=\\d+; )?사유 있음\\("
                            + reason.length()
                            + "자\\)(; 이전 보류 기록=\\d+)?"));
  }

  @Test
  void 해제_사유는_500자까지_받고_넘으면_400이며_보류는_그대로다() throws Exception {
    stepUp(session);
    holdDirectly("분쟁");
    assertFieldError(
        post(path("release"), "{\"reason\":\"" + "가".repeat(501) + "\"}", session),
        "reason",
        "TOO_LONG");
    assertThat(storedReason()).isEqualTo("분쟁");
    post(path("release"), "{\"reason\":\"" + "가".repeat(500) + "\"}", session)
        .andExpect(status().isOk());
  }

  private long seenVersion() throws Exception {
    return json(mockMvc
            .perform(MockMvcRequestBuilders.get("/api/ops/file-retention").cookie(session))
            .andExpect(status().isOk())
            .andReturn())
        .get("items")
        .get(0)
        .get("holdVersion")
        .asLong();
  }

  private ResultActions hold(String reason, int days, Long version) throws Exception {
    return post(
        path("hold"),
        "{\"reason\":\"" + reason + "\",\"days\":" + days + ",\"holdVersion\":" + version + "}",
        session);
  }

  private ResultActions release(Long version) throws Exception {
    return post(path("release"), "{\"reason\":\"끝\",\"holdVersion\":" + version + "}", session);
  }

  @Test
  void 화면이_본_뒤_사유나_기한이_바뀌거나_풀었다_다시_건_보류는_해제하지_않는다() throws Exception {
    stepUp(session);
    assertThat(seenVersion()).isZero();
    hold("분쟁", 30, 0L).andExpect(status().isOk());

    long first = seenVersion();
    hold("소송", 30, null).andExpect(status().isOk());
    assertError(release(first), ErrorCode.VERSION_CONFLICT);

    long second = seenVersion();
    hold("소송", 60, null).andExpect(status().isOk());
    assertError(release(second), ErrorCode.VERSION_CONFLICT);

    long third = seenVersion();
    release(null).andExpect(status().isOk());
    assertError(release(third), ErrorCode.VERSION_CONFLICT);
    hold("소송", 60, null).andExpect(status().isOk());
    assertError(release(third), ErrorCode.VERSION_CONFLICT);

    assertThat(storedReason()).isEqualTo("소송");
    assertThat(auditCount("FILE_RETENTION_RELEASED")).isEqualTo(1);
    release(seenVersion()).andExpect(status().isOk());
    assertThat(storedReason()).isNull();
  }

  @Test
  void 화면이_본_뒤_바뀐_보류는_덮어쓰지_않고_응답의_값으로_이어서_바꿀_수_있다() throws Exception {
    stepUp(session);
    long version =
        json(hold("분쟁", 30, 0L).andExpect(status().isOk()).andReturn()).get("holdVersion").asLong();
    assertThat(version).isEqualTo(seenVersion()).isPositive();
    assertError(hold("덮어쓰기", 1, 0L), ErrorCode.VERSION_CONFLICT);
    assertThat(storedReason()).isEqualTo("분쟁");
    assertThat(auditCount("FILE_RETENTION_HELD")).isEqualTo(1);
    hold("연장", 90, version).andExpect(status().isOk());
    assertThat(storedReason()).isEqualTo("연장");
  }

  @Test
  void 같은_상태를_본_해제와_보류가_동시에_오면_하나만_된다() throws Exception {
    stepUp(session);
    hold("분쟁", 30, null).andExpect(status().isOk());
    long version = seenVersion();
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var held =
          pool.submit(
              () -> {
                start.await();
                return hold("연장", 90, version).andReturn().getResponse().getStatus();
              });
      var released =
          pool.submit(
              () -> {
                start.await();
                return release(version).andReturn().getResponse().getStatus();
              });
      start.countDown();
      assertThat(List.of(held.get(60, TimeUnit.SECONDS), released.get(60, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(200, 409);
    }
  }

  @Test
  void 다른_역할과_비로그인은_재인증해도_막히고_이미_해제한_대상은_404다() throws Exception {
    Cookie other = sessionOf(operator("박운영", OperatorRole.OPS));
    stepUp(other);
    holdDirectly("분쟁");
    assertError(post(path("release"), "{}", other), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(jsonPost(path("hold"), HOLD)), ErrorCode.UNAUTHENTICATED);
    stepUp(session);
    post(path("release"), "{}", session).andExpect(status().isOk());
    assertError(post(path("release"), "{}", session), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(auditCount("FILE_RETENTION_RELEASED")).isEqualTo(1);
  }

  private String snapshot() {
    return jdbcTemplate.queryForObject(
        "SELECT to_jsonb(t)::text || (SELECT count(*) FROM stored_file_retention_event) || ' ' ||"
            + " (SELECT count(*) FROM ops_audit_log) FROM stored_file_retention t WHERE t.id = ?",
        String.class,
        targetId);
  }

  private void disconnect(int backend) {
    assertThat(
            jdbcTemplate.queryForObject("SELECT pg_terminate_backend(?)", Boolean.class, backend))
        .isTrue();
  }

  private ResultActions disconnectedWhileWaiting(String action, String body, Lock lock)
      throws Exception {
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> response =
          transaction.execute(
              status -> {
                lock.hold(jdbcTemplate);
                var running = pool.submit(() -> post(path(action), body, session));
                disconnect(LockWaits.awaitWaiter(jdbcTemplate, running, lock));
                return running;
              });
      return response.get(60, TimeUnit.SECONDS);
    }
  }

  private ResultActions disconnectedAtFileLock(String action, String body) throws Exception {
    doAnswer(
            call -> {
              int backend = jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
              var elsewhere = new TransactionTemplate(transaction.getTransactionManager());
              elsewhere.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
              elsewhere.executeWithoutResult(status -> disconnect(backend));
              return call.callRealMethod();
            })
        .when(holds)
        .storedFileDeletionInFlight(targetId);
    try {
      return post(path(action), body, session);
    } finally {
      reset(holds);
    }
  }

  @Test
  void 대상_잠금을_얻다가_DB_연결이_끊기면_503이고_바뀐_것이_없어_그대로_다시_할_수_있다() throws Exception {
    stepUp(session);
    for (Lock lock :
        List.of(
            Lock.row("operator_account", operator.id()),
            Lock.advisory("deletion-hold-scope"),
            Lock.row("stored_file_retention", targetId))) {
      unavailableThenAccepted("hold", HOLD, () -> disconnectedWhileWaiting("hold", HOLD, lock));
      unavailableThenAccepted(
          "release", "{}", () -> disconnectedWhileWaiting("release", "{}", lock));
    }
    unavailableThenAccepted("hold", HOLD, () -> disconnectedAtFileLock("hold", HOLD));
    unavailableThenAccepted("release", "{}", () -> disconnectedAtFileLock("release", "{}"));
  }

  private void unavailableThenAccepted(
      String action, String body, Callable<ResultActions> disconnected) throws Exception {
    String before = snapshot();
    assertError(disconnected.call(), ErrorCode.SERVICE_UNAVAILABLE);
    assertThat(snapshot()).isEqualTo(before);
    post(path(action), body, session).andExpect(status().isOk());
  }

  @Test
  void 변경을_쓴_뒤에_DB_연결이_끊기면_503으로_단정하지_않는다() throws Exception {
    stepUp(session);
    String before = snapshot();
    assertError(
        disconnectedWhileWaiting("hold", HOLD, Lock.inserts("ops_audit_log")),
        ErrorCode.INTERNAL_ERROR);
    assertThat(snapshot()).isEqualTo(before);
    holdDirectly("분쟁");
    before = snapshot();
    assertError(
        disconnectedWhileWaiting("release", "{}", Lock.inserts("ops_audit_log")),
        ErrorCode.INTERNAL_ERROR);
    assertThat(snapshot()).isEqualTo(before);
  }
}
