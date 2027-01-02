package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.domain.contract.service.ContractScheduleRetryScheduler;
import com.sairo.be.domain.contract.service.LeasePeriodScan;
import com.sairo.be.domain.home.service.NotificationPublisherService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.contract.followup-extended-enabled=true",
      "sairo.contract.followup-extended-from=2020-01-01"
    })
class ContractScheduleFollowupIntegrationTest extends ContractIntegrationTestBase {

  @Autowired private ContractFollowupService followupService;
  @Autowired private ContractScheduleNoticeService noticeService;
  @Autowired private LeasePeriodScan scan;
  @Autowired private PlatformTransactionManager transactionManager;
  @MockitoSpyBean private NotificationPublisherService publisher;

  private long schedule(long contractId, String type, int sequence, LocalDate date, long amount)
      throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/contracts/" + contractId + "/payment-schedules",
                        "{\"installmentType\":\""
                            + type
                            + "\",\"sequenceNo\":"
                            + sequence
                            + ",\"scheduledDate\":\""
                            + date
                            + "\",\"scheduledAmount\":"
                            + amount
                            + "}",
                        ownerCookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("scheduleId")
        .longValue();
  }

  private long pay(long scheduleId, long amount, String extra) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/payment-schedules/" + scheduleId + "/transactions",
                        "{\"actualAmount\":"
                            + amount
                            + ",\"actualDate\":\""
                            + today()
                            + "\""
                            + extra
                            + "}",
                        ownerCookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("transactionId")
        .longValue();
  }

  private Map<String, Object> task(String type, long contractId) {
    List<Map<String, Object>> rows =
        jdbcTemplate.queryForList(
            "SELECT title, status, due_date FROM task WHERE source_type = ? AND source_id = ?",
            type,
            contractId);
    assertThat(rows.size()).isLessThanOrEqualTo(1);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private String settlement(long contractId) {
    return text("SELECT settlement_status FROM contract WHERE id = ?", contractId);
  }

  private long notices(long contractId, String phrase) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_SCHEDULE_DUE' AND"
            + " target_type = 'CONTRACT' AND target_id = ? AND message LIKE ?",
        contractId,
        "%" + phrase + "%");
  }

  @Test
  void 중도금_업무는_다음_미지급_회차로_옮겨_가고_모두_지급하면_완료되며_정정하면_다시_열린다() throws Exception {
    long id = createJeonse(property, today().plusDays(60), today().plusYears(2));
    long first = schedule(id, "INTERIM", 1, today().plusDays(10), 50_000_000);
    long second = schedule(id, "INTERIM", 2, today().plusDays(30), 50_000_000);

    assertThat(task("CONTRACT_INTERIM", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(10)));
    assertThat((String) task("CONTRACT_INTERIM", id).get("title")).startsWith("중도금 1차 예정 · ");
    assertThat(task("CONTRACT_MOVE_IN", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(60)));

    pay(first, 20_000_000, "");
    assertThat(task("CONTRACT_INTERIM", id))
        .containsEntry("due_date", Date.valueOf(today().plusDays(10)));
    pay(first, 30_000_000, "");
    assertThat(task("CONTRACT_INTERIM", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(30)));
    long last = pay(second, 50_000_000, "");
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");

    pay(
        second,
        10_000_000,
        ",\"supersedesTransactionId\":" + last + ",\"correctionReason\":\"금액 오기록\"");
    assertThat(task("CONTRACT_INTERIM", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(30)));
    assertThat(settlement(id)).isEqualTo("UNDECIDED");
  }

  @Test
  void 잔금_지급을_기록하면_잔금_상태와_업무가_따라가고_자동으로_올린_상태만_정정으로_내린다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long balance = schedule(id, "BALANCE", 1, today().plusDays(20), 100_000_000);

    pay(balance, 40_000_000, "");
    assertThat(settlement(id)).isEqualTo("PARTIAL");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    long rest = pay(balance, 60_000_000, "");
    assertThat(settlement(id)).isEqualTo("COMPLETE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
    assertThat(
            longValue(
                "SELECT count(*) FROM contract_status_history WHERE contract_id = ? AND track ="
                    + " 'SETTLEMENT' AND changed_by_membership_id = ?",
                id,
                ownerMembership))
        .isEqualTo(2);

    long corrected =
        pay(
            balance,
            10_000_000,
            ",\"supersedesTransactionId\":" + rest + ",\"correctionReason\":\"금액 오기록\"");
    assertThat(settlement(id)).isEqualTo("PARTIAL");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/contracts/" + id + "/settlement-status",
                "{\"toStatus\":\"COMPLETE\",\"reason\":\"현장에서 확인\"}",
                ownerCookie,
                contractVersion(id)))
        .andExpect(status().isOk());
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
    pay(
        balance,
        5_000_000,
        ",\"supersedesTransactionId\":" + corrected + ",\"correctionReason\":\"다시 정정\"");
    assertThat(settlement(id)).isEqualTo("COMPLETE");
  }

  @Test
  void 일정_알림은_단계마다_한_번이고_날짜가_바뀌면_새_날짜로_보내며_지급이_끝나면_보내지_않는다() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long id =
        create(
                property,
                jeonse(
                    agent.membership().getId(),
                    today(),
                    today().plusDays(7),
                    today().plusYears(2),
                    ""),
                ownerCookie)
            .get("contractId")
            .longValue();
    long interim = schedule(id, "INTERIM", 1, today().plusDays(1), 50_000_000);
    schedule(id, "INTERIM", 2, today().plusDays(8), 50_000_000);

    assertThat(noticeService.publishDue()).isEqualTo(3);
    assertThat(noticeService.publishDue()).isZero();
    assertThat(notices(id, "중도금 1차 예정일이 1일 남았습니다")).isEqualTo(2);
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(2);
    assertThat(notices(id, "입주 예정일이 7일 남았습니다")).isEqualTo(2);
    assertThat(notices(id, "중도금 2차")).isZero();
    assertThat(notices(id, "이임차")).isZero();

    jdbcTemplate.update(
        "UPDATE contract SET balance_due_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(5)),
        id);
    assertThat(noticeService.publishDue()).isEqualTo(1);
    assertThat(notices(id, "잔금 예정일이 5일 남았습니다")).isEqualTo(2);

    pay(interim, 50_000_000, "");
    jdbcTemplate.update(
        "UPDATE contract_payment_schedule SET scheduled_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(3)),
        interim);
    jdbcTemplate.update("UPDATE contract SET settlement_status = 'NONE' WHERE id = ?", id);
    assertThat(noticeService.publishDue()).isZero();
  }

  @Test
  void 배치는_빠진_중도금과_입주_업무만_한_번_만들고_지난_입주와_재계약은_만들지_않는다() throws Exception {
    long id = createJeonse(property, today().plusDays(15), today().plusYears(2));
    schedule(id, "INTERIM", 1, today().plusDays(5), 50_000_000);
    jdbcTemplate.update(
        "DELETE FROM task WHERE source_type IN ('CONTRACT_INTERIM','CONTRACT_MOVE_IN')");

    assertThat(followupService.createExtendedDue()).isEqualTo(1);
    assertThat(followupService.createExtendedDue()).isZero();
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "TODO");
    assertThat(task("CONTRACT_MOVE_IN", id)).containsEntry("status", "TODO");

    long pastProperty = addressedProperty(ownerCookie, "지난 입주 매물", "서울시 마포구 합정동 2");
    long past = createJeonse(pastProperty, today().minusDays(5), today().plusYears(1));
    assertThat(task("CONTRACT_MOVE_IN", past)).isNull();
    long renewed =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/contracts/" + past + "/renew",
                            jeonse(
                                ownerMembership,
                                today(),
                                today().plusYears(1).plusDays(1),
                                today().plusYears(3),
                                ""),
                            ownerCookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("contractId")
            .longValue();
    assertThat(task("CONTRACT_MOVE_IN", renewed)).isNull();
    assertThat(followupService.createExtendedDue()).isZero();
  }

  @Test
  void 계약_일정은_결산의_달과_날짜_불일치를_알려_주고_중개보조원_업무에는_계약_일정이_없다() throws Exception {
    LocalDate balance = today().plusDays(20);
    LocalDate end = today().plusYears(2);
    long id = createJeonse(property, balance, end);
    schedule(id, "INTERIM", 1, today().plusDays(5), 50_000_000);
    schedule(id, "BALANCE", 1, today().plusDays(25), 100_000_000);

    JsonNode plan = getJson("/api/contracts/" + id + "/followup-plan", ownerCookie);
    assertThat(plan.get("extendedTasksEnabled").booleanValue()).isTrue();
    assertThat(plan.get("balanceDateMismatch").booleanValue()).isTrue();
    assertThat(plan.get("settlementMonths").get("agreedFee").asString())
        .isEqualTo(YearMonth.from(balance).toString());
    assertThat(plan.get("settlementMonths").get("leaseMaturity").asString())
        .isEqualTo(YearMonth.from(end).toString());
    assertThat(plan.get("items")).hasSize(4);
    assertThat(plan.get("items").get(0).get("kind").asString()).isEqualTo("INTERIM");
    assertThat(plan.get("items").get(0).get("daysLeft").longValue()).isEqualTo(5);
    assertThat(plan.get("items").get(0).get("taskStatus").asString()).isEqualTo("TODO");
    assertThat(plan.get("items").get(3).get("kind").asString()).isEqualTo("LEASE_EXPIRY");

    mockMvc
        .perform(authedGet("/api/tasks?sourceType=CONTRACT_INTERIM", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].sourceId").value(id));
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    jdbcTemplate.update(
        "UPDATE task SET assignee_membership_id = ? WHERE source_id = ?",
        deputy.membership().getId(),
        id);
    mockMvc
        .perform(authedGet("/api/tasks", cookieOf(deputy)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));

    jdbcTemplate.update("UPDATE contract SET contract_status = 'ENDED' WHERE id = ?", id);
    assertThat(getJson("/api/contracts/" + id + "/followup-plan", ownerCookie).get("items"))
        .isEmpty();
  }

  private void settle(long contractId, String status) throws Exception {
    settle(contractId, status, "현장에서 확인");
  }

  private void settle(long contractId, String status, String reason) throws Exception {
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/contracts/" + contractId + "/settlement-status",
                "{\"toStatus\":\"" + status + "\",\"reason\":\"" + reason + "\"}",
                ownerCookie,
                contractVersion(contractId)))
        .andExpect(status().isOk());
  }

  @Test
  void 자동으로_끝난_잔금에_회차를_더하면_상태와_업무를_다시_연다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long first = schedule(id, "BALANCE", 1, today().plusDays(20), 60_000_000);
    pay(first, 60_000_000, "");
    assertThat(settlement(id)).isEqualTo("COMPLETE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");

    long second = schedule(id, "BALANCE", 2, today().plusDays(25), 40_000_000);

    assertThat(settlement(id)).isEqualTo("PARTIAL");
    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(25)));
    assertThat(balanceDue(id)).isEqualTo(today().plusDays(25).toString());
    pay(second, 40_000_000, "");
    assertThat(settlement(id)).isEqualTo("COMPLETE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
  }

  @Test
  void 사람이_끝낸_잔금은_회차를_더해도_그대로_둔다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long first = schedule(id, "BALANCE", 1, today().plusDays(20), 60_000_000);
    pay(first, 10_000_000, "");
    settle(id, "COMPLETE");

    schedule(id, "BALANCE", 2, today().plusDays(25), 40_000_000);

    assertThat(settlement(id)).isEqualTo("COMPLETE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
  }

  @Test
  void 직원이_되돌린_잔금_상태는_계약금을_내도_그대로이고_업무도_열려_있다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long deposit = schedule(id, "DEPOSIT", 1, today(), 30_000_000);
    long balance = schedule(id, "BALANCE", 1, today().plusDays(20), 60_000_000);
    pay(balance, 60_000_000, "");
    assertThat(settlement(id)).isEqualTo("COMPLETE");
    settle(id, "PARTIAL");

    pay(deposit, 30_000_000, "");

    assertThat(settlement(id)).isEqualTo("PARTIAL");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    assertThat(followupService.createExtendedDue()).isZero();
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    assertThat(balanceDue(id)).isEqualTo(today().plusDays(20).toString());
  }

  @Test
  void 직원이_자동_변경과_같은_사유로_끝낸_잔금은_회차를_더해도_그대로_둔다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long first = schedule(id, "BALANCE", 1, today().plusDays(20), 60_000_000);
    pay(first, 10_000_000, "");
    settle(id, "COMPLETE", "잔금 지급 기록에 따라 변경");

    schedule(id, "BALANCE", 2, today().plusDays(25), 40_000_000);

    assertThat(settlement(id)).isEqualTo("COMPLETE");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT change_origin FROM contract_status_history WHERE contract_id = ? AND track"
                    + " = 'SETTLEMENT' ORDER BY id",
                String.class,
                id))
        .containsExactly("AUTO", null);
  }

  @Test
  void 배치는_쪽을_끝까지_넘기고_잠긴_계약은_건너뛴_뒤_다음_실행에서_만든다() throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      long place = addressedProperty(ownerCookie, "쪽 매물 " + i, "서울시 마포구 합정동 3" + i);
      ids.add(createJeonse(place, today().plusDays(i * 5L), today().plusYears(2)));
    }
    jdbcTemplate.update("DELETE FROM task WHERE source_type = 'CONTRACT_MOVE_IN'");
    long locked = ids.get(1);
    var pool = Executors.newSingleThreadExecutor();
    try {
      Integer created =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.queryForList(
                        "SELECT id FROM contract WHERE id = ? FOR UPDATE", locked);
                    try {
                      return pool.submit(() -> followupService.createExtendedDue(1))
                          .get(60, TimeUnit.SECONDS);
                    } catch (Exception e) {
                      throw new IllegalStateException(e);
                    }
                  });
      assertThat(created).isEqualTo(2);
    } finally {
      pool.shutdownNow();
    }
    assertThat(task("CONTRACT_MOVE_IN", ids.get(0))).isNotNull();
    assertThat(task("CONTRACT_MOVE_IN", locked)).isNull();
    assertThat(task("CONTRACT_MOVE_IN", ids.get(2))).isNotNull();

    assertThat(followupService.createExtendedDue(1)).isEqualTo(1);
    assertThat(task("CONTRACT_MOVE_IN", locked)).isNotNull();
  }

  @Test
  void 며칠_전에_빠진_입주_업무는_일주일_안이면_다시_만든다() throws Exception {
    long recent = createJeonse(property, today().plusDays(1), today().plusYears(2));
    long oldProperty = addressedProperty(ownerCookie, "오래된 매물", "서울시 마포구 합정동 4");
    long old = createJeonse(oldProperty, today().plusDays(1), today().plusYears(2));
    moveInPassed(recent, 3);
    moveInPassed(old, 8);

    assertThat(followupService.createExtendedDue()).isEqualTo(1);

    assertThat(taskDate("CONTRACT_MOVE_IN", recent)).isEqualTo(today().minusDays(3));
    assertThat(task("CONTRACT_MOVE_IN", old)).isNull();
  }

  private void moveInPassed(long contractId, int days) {
    jdbcTemplate.update(
        "DELETE FROM task WHERE source_type = 'CONTRACT_MOVE_IN' AND source_id = ?", contractId);
    jdbcTemplate.update(
        "UPDATE contract SET lease_start_date = ?, created_at = now() - interval '30 days' WHERE"
            + " id = ?",
        Date.valueOf(today().minusDays(days)),
        contractId);
  }

  @Test
  void 중단된_발송은_회수해_다시_보내고_진행_중인_발송은_건드리지_않는다() throws Exception {
    long id = dueContract();
    startedBefore(id, "10 minutes");
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일")).isZero();

    startedBefore(id, "2 hours");
    noticeService.publishDue();
    noticeService.publishDue();

    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);
    assertThat(text("SELECT status FROM system_job_run WHERE idempotency_key = ?", balanceKey(id)))
        .isEqualTo("SUCCESS");
  }

  private void startedBefore(long contractId, String age) {
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, office_id, idempotency_key, status, scheduled_at,"
            + " started_at) VALUES ('contract-schedule-notice', ?, ?, 'RUNNING', now(), now() -"
            + " ?::interval) ON CONFLICT (idempotency_key) DO UPDATE SET started_at ="
            + " excluded.started_at",
        officeId,
        balanceKey(contractId),
        age);
  }

  @Test
  void 받는_사람_한_명에게라도_저장하지_못하면_아무에게도_남기지_않고_다음에_한_번씩_보낸다() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long id = dueContract();
    jdbcTemplate.update(
        "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
        agent.membership().getId(),
        id);
    doThrow(new IllegalStateException("저장 실패"))
        .when(publisher)
        .publish(argThat(n -> n != null && agent.user().getId().equals(n.recipientUserId())));

    noticeService.publishDue();

    assertThat(notices(id, "")).isZero();
    assertThat(text("SELECT status FROM system_job_run WHERE idempotency_key = ?", balanceKey(id)))
        .isEqualTo("FAILED");

    reset(publisher);
    noticeService.publishDue();
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(2);
  }

  @Test
  void 계약을_볼_수_없는_역할이_되면_받은_일정_알림도_보이지_않는다() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long membership = agent.membership().getId();
    long id = dueContract();
    jdbcTemplate.update(
        "UPDATE contract SET managing_membership_id = ? WHERE id = ?", membership, id);
    noticeService.publishDue();
    List<Long> before = scheduleNoticeIds(agent);
    assertThat(before).isNotEmpty();

    grantStepUp(ownerCookie);
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/memberships/" + membership + "/role",
                "{\"role\":\"DEPUTY\"}",
                ownerCookie,
                longValue("SELECT version FROM office_membership WHERE id = ?", membership)))
        .andExpect(status().isOk());

    assertThat(scheduleNoticeIds(agent)).isEmpty();
  }

  private List<Long> scheduleNoticeIds(TestData.Staff staff) throws Exception {
    List<Long> ids = new ArrayList<>();
    for (JsonNode item : getJson("/api/notifications", cookieOf(staff)).get("items")) {
      if ("CONTRACT_SCHEDULE_DUE".equals(item.get("type").asString())) {
        ids.add(item.get("notificationId").longValue());
      }
    }
    return ids;
  }

  @Test
  void 잔금_완료를_되돌리면_잔금_업무만_다시_열린다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    schedule(id, "INTERIM", 1, today().plusDays(5), 50_000_000);
    schedule(id, "BALANCE", 1, today().plusDays(20), 60_000_000);
    settle(id, "COMPLETE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
    jdbcTemplate.update(
        "UPDATE task SET status = 'DONE', completed_at = now() WHERE source_type ="
            + " 'CONTRACT_INTERIM' AND source_id = ?",
        id);

    settle(id, "PARTIAL");

    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");
  }

  private String balanceDue(long contractId) throws Exception {
    for (JsonNode item :
        getJson("/api/contracts/" + contractId + "/followup-plan", ownerCookie).get("items")) {
      if ("BALANCE".equals(item.get("kind").asString())) {
        return item.get("dueDate").asString();
      }
    }
    return null;
  }

  private boolean waitsForUs(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND"
                      + " pg_backend_pid() = ANY (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    return waiting;
  }

  private static String balanceKey(long contractId) {
    return "contract-schedule-notice:" + contractId + ":BALANCE:0:" + today().plusDays(7) + ":D7";
  }

  private void publishBetweenChecks(long contractId, String change, Object... args)
      throws Exception {
    TransactionTemplate separate = new TransactionTemplate(transactionManager);
    separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> published =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    tx.setRollbackOnly();
                    jdbcTemplate.update(
                        "INSERT INTO system_job_run (job_name, office_id, idempotency_key, status,"
                            + " scheduled_at) VALUES ('contract-schedule-notice', ?, ?,"
                            + " 'RUNNING', now())",
                        officeId,
                        balanceKey(contractId));
                    Future<Integer> submitted = pool.submit(() -> noticeService.publishDue());
                    assertThat(waitsForUs(submitted)).isTrue();
                    separate.executeWithoutResult(inner -> jdbcTemplate.update(change, args));
                    return submitted;
                  });
      published.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private void publishWhile(long contractId, String change, Object... args) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              tx -> {
                jdbcTemplate.update(change, args);
                Future<Integer> submitted = pool.submit(() -> noticeService.publishDue());
                assertThat(finished(submitted)).isZero();
              });
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            text(
                "SELECT status || ' ' || error_code FROM system_job_run WHERE idempotency_key = ?",
                balanceKey(contractId)))
        .isEqualTo("FAILED CONTRACT_LOCKED");
  }

  private static <V> V finished(Future<V> other) {
    try {
      return other.get(60, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private long inAnotherOffice(LocalDate start) throws Exception {
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(other);
    return create(
            addressedProperty(cookie, "다른 사무소 매물", "서울시 마포구 합정동 7"),
            jeonse(other.membership().getId(), today(), start, today().plusYears(2), ""),
            cookie)
        .get("contractId")
        .longValue();
  }

  private void holdOffice() {
    jdbcTemplate.queryForList(
        "SELECT pg_advisory_xact_lock(hashtextextended('office-members:"
            + officeId
            + "', 0))::text");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 잠긴_계약이나_사무소가_있어도_뒤_사무소에_알리고_풀리면_끝에_다시_보낸다(boolean wholeOffice) throws Exception {
    long held = dueContract();
    long later = inAnotherOffice(today().plusDays(7));
    var reached = new CountDownLatch(1);
    var released = new CountDownLatch(1);
    doAnswer(
            call -> {
              if (Long.valueOf(later).equals(call.<Notice>getArgument(0).targetId())) {
                reached.countDown();
                assertThat(released.await(60, TimeUnit.SECONDS)).isTrue();
              }
              return call.callRealMethod();
            })
        .when(publisher)
        .publish(any());
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> published =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    if (wholeOffice) {
                      holdOffice();
                    } else {
                      jdbcTemplate.queryForList(
                          "SELECT id FROM contract WHERE id = ? FOR UPDATE", held);
                    }
                    Future<Integer> submitted = pool.submit(() -> noticeService.publishDue());
                    try {
                      assertThat(reached.await(60, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                      throw new IllegalStateException(e);
                    }
                    return submitted;
                  });
      assertThat(notices(held, "")).isZero();
      released.countDown();
      assertThat(finished(published)).isEqualTo(4);
    } finally {
      released.countDown();
      pool.shutdownNow();
    }
    for (long id : List.of(held, later)) {
      assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);
      assertThat(notices(id, "입주 예정일이 7일 남았습니다")).isEqualTo(1);
    }
    assertThat(noticeService.publishDue()).isZero();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 잠긴_사무소가_있어도_뒤_사무소의_업무를_만들고_풀리면_끝에_다시_만든다(boolean maturity) throws Exception {
    long held = createJeonse(property, today(), today().plusYears(2));
    long later = inAnotherOffice(today());
    String type = maturity ? "CONTRACT_MATURITY" : "CONTRACT_MOVE_IN";
    if (maturity) {
      jdbcTemplate.update(
          "UPDATE contract SET lease_end_date = ?", Date.valueOf(today().plusDays(60)));
    } else {
      jdbcTemplate.update("DELETE FROM task WHERE source_type = ?", type);
    }
    TransactionTemplate office = new TransactionTemplate(transactionManager);
    office.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> created =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.execute("LOCK TABLE task IN SHARE MODE");
                    return office.execute(
                        inner -> {
                          holdOffice();
                          Future<Integer> submitted =
                              pool.submit(
                                  () ->
                                      maturity
                                          ? followupService.createDue()
                                          : followupService.createExtendedDue());
                          assertThat(writesTask(submitted)).isTrue();
                          return submitted;
                        });
                  });
      assertThat(finished(created)).isEqualTo(2);
    } finally {
      pool.shutdownNow();
    }
    assertThat(task(type, held)).containsEntry("status", "TODO");
    assertThat(task(type, later)).containsEntry("status", "TODO");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 잠겨서_못_보낸_당일_일정만_같은_날_풀린_뒤에_한_번_보낸다(boolean wholeOffice) throws Exception {
    long dueToday = createJeonse(property, today(), today().plusYears(2));
    long dueLater =
        create(
                addressedProperty(ownerCookie, "다음 주 매물", "서울시 마포구 합정동 8"),
                jeonse(
                    owner.membership().getId(),
                    today(),
                    today().plusDays(7),
                    today().plusYears(2),
                    ""),
                ownerCookie)
            .get("contractId")
            .longValue();
    assertThat(noticeService.retryDueToday()).isZero();
    assertThat(notices(dueToday, "")).isZero();

    var pool = Executors.newSingleThreadExecutor();
    try {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              tx -> {
                if (wholeOffice) {
                  holdOffice();
                } else {
                  jdbcTemplate.queryForList(
                      "SELECT id FROM contract WHERE id IN (?, ?) FOR UPDATE", dueToday, dueLater);
                }
                assertThat(finished(pool.submit(() -> noticeService.publishDue()))).isZero();
                assertThat(finished(pool.submit(() -> noticeService.retryDueToday()))).isZero();
              });
    } finally {
      pool.shutdownNow();
    }
    assertThat(notices(dueToday, "")).isZero();

    String failed = "UPDATE system_job_run SET started_at = started_at %s interval '2 days'";
    jdbcTemplate.update(failed.formatted("-"));
    assertThat(noticeService.retryDueToday()).isZero();
    jdbcTemplate.update(failed.formatted("+"));

    assertThat(noticeService.retryDueToday()).isEqualTo(2);
    assertThat(notices(dueToday, "잔금 예정일이 오늘입니다")).isEqualTo(1);
    assertThat(notices(dueToday, "입주 예정일이 오늘입니다")).isEqualTo(1);
    assertThat(notices(dueLater, "")).isZero();
    assertThat(noticeService.retryDueToday()).isZero();

    assertThat(noticeService.publishDue()).isEqualTo(2);
    assertThat(notices(dueLater, "7일 남았습니다")).isEqualTo(2);
    assertThat(notices(dueToday, "")).isEqualTo(2);
  }

  private void scanLocked(String age) {
    jdbcTemplate.update("DELETE FROM shedlock WHERE name = 'lease-period-scan'");
    if (age != null) {
      jdbcTemplate.update(
          "INSERT INTO shedlock (name, lock_until, locked_at, locked_by) VALUES"
              + " ('lease-period-scan', timezone('utc', now() - ?::interval),"
              + " timezone('utc', now() - ?::interval), '이전 서버')",
          age,
          age);
    }
  }

  private void scanRecorded(String status, int attempts, String age) {
    jdbcTemplate.update("DELETE FROM system_job_run WHERE job_name = 'lease-period-scan'");
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, idempotency_key, status, attempt_count, started_at)"
            + " VALUES ('lease-period-scan', ?, ?, ?, now() - ?::interval)",
        "lease-period-scan:" + today(),
        status,
        attempts,
        age);
  }

  private String scanRecord() {
    return text(
        "SELECT status || ' ' || attempt_count FROM system_job_run WHERE idempotency_key = ?",
        "lease-period-scan:" + today());
  }

  private long scheduledToday() throws Exception {
    long id = createJeonse(property, today(), today().plusYears(2));
    jdbcTemplate.update("DELETE FROM task WHERE source_type = 'CONTRACT_MOVE_IN'");
    return id;
  }

  private void assertScannedOnce(long contractId) {
    assertThat(task("CONTRACT_MOVE_IN", contractId)).containsEntry("status", "TODO");
    assertThat(notices(contractId, "잔금 예정일이 오늘입니다")).isEqualTo(1);
    assertThat(notices(contractId, "입주 예정일이 오늘입니다")).isEqualTo(1);
    assertThat(notices(contractId, "")).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 자정에_서버가_없었으면_다시_켜진_서버가_늦게_한_번만_돌린다(boolean ranBefore) throws Exception {
    long id = scheduledToday();
    scanLocked(ranBefore ? "1 day" : null);
    var scheduler = new ContractScheduleRetryScheduler(scan, noticeService);
    try {
      scheduler.run();
      assertScannedOnce(id);
      assertThat(scanRecord()).isEqualTo("SUCCESS 1");

      jdbcTemplate.update("DELETE FROM task WHERE source_type = 'CONTRACT_MOVE_IN'");
      scheduler.run();
      assertThat(task("CONTRACT_MOVE_IN", id)).isNull();
      assertThat(notices(id, "")).isEqualTo(2);
      assertThat(scanRecord()).isEqualTo("SUCCESS 1");

      scan.runScheduled();
      assertScannedOnce(id);
    } finally {
      scanLocked(null);
    }
  }

  @Test
  void 자정_작업이_돌았거나_기능을_켜기_전의_서버가_돌렸으면_다시_돌리지_않는다() throws Exception {
    long id = scheduledToday();
    var scheduler = new ContractScheduleRetryScheduler(scan, noticeService);
    try {
      scanLocked("0 seconds");
      scheduler.run();
      assertThat(notices(id, "")).isZero();

      scanLocked(null);
      for (String record : List.of("RUNNING 1", "FAILED 3")) {
        String[] parts = record.split(" ");
        scanRecorded(parts[0], Integer.parseInt(parts[1]), "1 minute");
        scheduler.run();
        assertThat(scanRecord()).isEqualTo(record);
        assertThat(notices(id, "")).isZero();
      }

      jdbcTemplate.update("DELETE FROM system_job_run WHERE job_name = 'lease-period-scan'");
      scan.runScheduled();
      assertScannedOnce(id);
      assertThat(scanRecord()).isEqualTo("SUCCESS 1");
      scheduler.run();
      assertScannedOnce(id);
    } finally {
      scanLocked(null);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"RUNNING", "FAILED"})
  void 도중에_꺼졌거나_실패한_자정_작업은_같은_날_이어서_끝낸다(String status) throws Exception {
    long id = scheduledToday();
    try {
      scanLocked("0 seconds");
      scanRecorded(status, 1, status.equals("RUNNING") ? "2 hours" : "1 minute");

      new ContractScheduleRetryScheduler(scan, noticeService).run();

      assertScannedOnce(id);
      assertThat(scanRecord()).isEqualTo("SUCCESS 2");
    } finally {
      scanLocked(null);
    }
  }

  @Test
  void 두_서버가_함께_늦은_작업을_시작해도_한_번만_돌고_알림도_한_번이다() throws Exception {
    long id = scheduledToday();
    scanLocked(null);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> servers = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        servers.add(
            pool.submit(
                () -> {
                  start.await();
                  new ContractScheduleRetryScheduler(scan, noticeService).run();
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> server : servers) {
        finished(server);
      }
    } finally {
      pool.shutdownNow();
      scanLocked(null);
    }
    assertScannedOnce(id);
    assertThat(scanRecord()).isEqualTo("SUCCESS 1");
  }

  private boolean writesTask(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND relation ="
                      + " 'task'::regclass)",
                  Boolean.class));
    }
    return waiting;
  }

  private long dueContract() throws Exception {
    return createJeonse(property, today().plusDays(7), today().plusYears(2));
  }

  @Test
  void 알림을_보내기_직전에_잔금일이_바뀌면_이전_날짜로_보내지_않는다() throws Exception {
    long id = dueContract();

    publishWhile(
        id,
        "UPDATE contract SET balance_due_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(5)),
        id);

    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isZero();
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 5일 남았습니다")).isEqualTo(1);
  }

  @Test
  void 알림을_보내기_직전에_잔금이_끝나면_보내지_않고_되돌리면_다시_보낸다() throws Exception {
    long id = dueContract();

    publishWhile(id, "UPDATE contract SET settlement_status = 'COMPLETE' WHERE id = ?", id);
    assertThat(notices(id, "잔금 예정일")).isZero();

    jdbcTemplate.update("UPDATE contract SET settlement_status = 'SCHEDULED' WHERE id = ?", id);
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);
  }

  @Test
  void 알림을_보내기_직전에_담당자가_바뀌면_새_담당자에게_보낸다() throws Exception {
    TestData.Staff before = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff after = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long id = dueContract();
    jdbcTemplate.update(
        "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
        before.membership().getId(),
        id);

    publishWhile(
        id,
        "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
        after.membership().getId(),
        id);
    noticeService.publishDue();

    assertThat(scheduleNoticesOf(before)).isZero();
    assertThat(scheduleNoticesOf(after)).isPositive();
  }

  private long scheduleNoticesOf(TestData.Staff staff) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_SCHEDULE_DUE' AND"
            + " recipient_user_id = ?",
        staff.user().getId());
  }

  @Test
  void 두_번째_확인_직전에_잔금일이_바뀌었다가_되돌아오면_알림을_다시_보낸다() throws Exception {
    long id = dueContract();

    publishBetweenChecks(
        id,
        "UPDATE contract SET balance_due_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(5)),
        id);
    assertThat(notices(id, "잔금 예정일")).isZero();
    assertThat(text("SELECT status FROM system_job_run WHERE idempotency_key = ?", balanceKey(id)))
        .isEqualTo("FAILED");

    jdbcTemplate.update(
        "UPDATE contract SET balance_due_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(7)),
        id);
    noticeService.publishDue();
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);
  }

  @Test
  void 두_번째_확인_직전에_잔금이_끝났다가_되돌아오면_알림을_다시_보낸다() throws Exception {
    long id = dueContract();

    publishBetweenChecks(id, "UPDATE contract SET settlement_status = 'COMPLETE' WHERE id = ?", id);
    assertThat(notices(id, "잔금 예정일")).isZero();

    jdbcTemplate.update("UPDATE contract SET settlement_status = 'SCHEDULED' WHERE id = ?", id);
    noticeService.publishDue();
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);
  }

  @Test
  void 두_번째_확인_직전에_담당자가_바뀌어도_새_담당자에게_보낸다() throws Exception {
    TestData.Staff before = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff after = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long id = dueContract();
    jdbcTemplate.update(
        "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
        before.membership().getId(),
        id);

    publishBetweenChecks(
        id,
        "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
        after.membership().getId(),
        id);

    assertThat(scheduleNoticesOf(before)).isZero();
    assertThat(scheduleNoticesOf(after)).isPositive();
  }

  @Test
  void 잔금일이_미정이면_아직_내지_않은_가장_빠른_회차의_날짜를_쓴다() throws Exception {
    long id =
        create(property, sale(ownerMembership, today(), ""), ownerCookie)
            .get("contractId")
            .longValue();
    long first = schedule(id, "BALANCE", 1, today().plusDays(5), 60_000_000);
    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("due_date", Date.valueOf(today().plusDays(5)));
    pay(first, 60_000_000, "");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");

    long second = schedule(id, "BALANCE", 2, today().plusDays(7), 40_000_000);

    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(7)));
    assertThat(balanceDue(id)).isEqualTo(today().plusDays(7).toString());
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);
    assertThat(notices(id, "잔금 예정일이 5일 남았습니다")).isZero();

    pay(second, 40_000_000, "");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
  }

  @Test
  void 잔금_회차가_둘_이상이면_업무_제목에_차수를_넣는다() throws Exception {
    long id =
        create(property, sale(ownerMembership, today(), ""), ownerCookie)
            .get("contractId")
            .longValue();
    long first = schedule(id, "BALANCE", 1, today().plusDays(5), 60_000_000);
    assertThat((String) task("CONTRACT_BALANCE", id).get("title")).startsWith("잔금 예정 · ");

    schedule(id, "BALANCE", 2, today().plusDays(35), 40_000_000);
    assertThat((String) task("CONTRACT_BALANCE", id).get("title")).startsWith("잔금 1차 예정 · ");

    pay(first, 60_000_000, "");
    assertThat((String) task("CONTRACT_BALANCE", id).get("title")).startsWith("잔금 2차 예정 · ");
  }

  @Test
  void 앞_회차를_내면_끝낸_잔금_업무도_다음_회차로_다시_열린다() throws Exception {
    long id =
        create(property, sale(ownerMembership, today(), ""), ownerCookie)
            .get("contractId")
            .longValue();
    long first = schedule(id, "BALANCE", 1, today().plusDays(5), 60_000_000);
    schedule(id, "BALANCE", 2, today().plusDays(35), 40_000_000);
    finishTasks(id);

    pay(first, 60_000_000, "");

    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(35)));
  }

  private void finishTasks(long contractId) {
    jdbcTemplate.update(
        "UPDATE task SET status = 'DONE', completed_at = now() WHERE source_id = ? AND source_type"
            + " IN ('CONTRACT_INTERIM','CONTRACT_BALANCE')",
        contractId);
  }

  private long correct(long scheduleId, long amount, long transactionId) throws Exception {
    return pay(
        scheduleId,
        amount,
        ",\"supersedesTransactionId\":" + transactionId + ",\"correctionReason\":\"금액 오기록\"");
  }

  @Test
  void 대금을_정정하면_지급이_풀린_회차의_업무만_다시_연다() throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long deposit = schedule(id, "DEPOSIT", 1, today(), 30_000_000);
    long interim = schedule(id, "INTERIM", 1, today().plusDays(10), 50_000_000);
    long balance = schedule(id, "BALANCE", 1, today().plusDays(20), 60_000_000);
    long depositPaid = pay(deposit, 30_000_000, "");
    finishTasks(id);

    correct(deposit, 10_000_000, depositPaid);
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");

    long part = pay(interim, 20_000_000, "");
    finishTasks(id);
    long full = correct(interim, 50_000_000, part);
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");
    long undone = correct(interim, 10_000_000, full);
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");

    jdbcTemplate.update(
        "UPDATE task SET status = 'TODO', completed_at = NULL WHERE source_id = ? AND source_type"
            + " = 'CONTRACT_INTERIM'",
        id);
    long again = correct(interim, 50_000_000, undone);
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");
    correct(interim, 10_000_000, again);
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "TODO");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");

    finishTasks(id);
    jdbcTemplate.update(
        "UPDATE task SET status = 'TODO', completed_at = NULL WHERE source_id = ? AND source_type"
            + " = 'CONTRACT_BALANCE'",
        id);
    long balancePaid = pay(balance, 60_000_000, "");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
    correct(balance, 10_000_000, balancePaid);
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    assertThat(task("CONTRACT_INTERIM", id)).containsEntry("status", "DONE");
  }

  private LocalDate taskDate(String type, long contractId) {
    return ((Date) task(type, contractId).get("due_date")).toLocalDate();
  }

  @Test
  void 계약_잔금일보다_이른_미지급_회차가_있으면_업무와_일정과_알림이_모두_그_날짜를_쓴다() throws Exception {
    long id = createJeonse(property, today().plusDays(30), today().plusYears(2));
    long first = schedule(id, "BALANCE", 1, today().plusDays(7), 60_000_000);
    schedule(id, "BALANCE", 2, today().plusDays(30), 40_000_000);

    assertThat(taskDate("CONTRACT_BALANCE", id)).isEqualTo(today().plusDays(7));
    assertThat(balanceDue(id)).isEqualTo(today().plusDays(7).toString());
    noticeService.publishDue();
    assertThat(notices(id, "잔금 예정일이 7일 남았습니다")).isEqualTo(1);

    pay(first, 60_000_000, "");
    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    assertThat(taskDate("CONTRACT_BALANCE", id)).isEqualTo(today().plusDays(30));
    assertThat(balanceDue(id)).isEqualTo(today().plusDays(30).toString());
  }

  @ParameterizedTest
  @ValueSource(strings = {"INTERIM", "BALANCE"})
  void 모두_낸_뒤_같은_날짜에_회차를_더하면_끝난_업무를_다시_연다(String type) throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long first = schedule(id, type, 1, today().plusDays(10), 50_000_000);
    pay(first, 50_000_000, "");
    assertThat(task("CONTRACT_" + type, id)).containsEntry("status", "DONE");

    long second = schedule(id, type, 2, today().plusDays(10), 40_000_000);

    assertThat(task("CONTRACT_" + type, id)).containsEntry("status", "TODO");
    assertThat(taskDate("CONTRACT_" + type, id)).isEqualTo(today().plusDays(10));
    pay(second, 40_000_000, "");
    assertThat(task("CONTRACT_" + type, id)).containsEntry("status", "DONE");
  }

  @ParameterizedTest
  @ValueSource(strings = {"INTERIM", "BALANCE"})
  void 같은_날짜의_앞_회차를_내면_손으로_끝낸_업무도_남은_회차로_다시_연다(String type) throws Exception {
    long id = createJeonse(property, today().plusDays(20), today().plusYears(2));
    long first = schedule(id, type, 1, today().plusDays(10), 50_000_000);
    schedule(id, type, 2, today().plusDays(10), 40_000_000);
    finishTasks(id);

    pay(first, 20_000_000, "");
    assertThat(task("CONTRACT_" + type, id)).containsEntry("status", "DONE");
    pay(first, 30_000_000, "");
    assertThat(task("CONTRACT_" + type, id)).containsEntry("status", "TODO");
    assertThat(taskDate("CONTRACT_" + type, id)).isEqualTo(today().plusDays(10));
  }

  @ParameterizedTest
  @ValueSource(strings = {"INTERIM", "BALANCE"})
  void 가져온_계약은_가져오기_전에_지난_회차로_업무를_만들지_않고_다음_회차를_따른다(String type) throws Exception {
    long id =
        create(property, sale(ownerMembership, today(), ""), ownerCookie)
            .get("contractId")
            .longValue();
    jdbcTemplate.update("UPDATE contract SET imported = true WHERE id = ?", id);

    schedule(id, type, 1, today().minusDays(3), 50_000_000);
    followupService.createExtendedDue();
    assertThat(task("CONTRACT_" + type, id)).isNull();

    schedule(id, type, 2, today().plusDays(9), 40_000_000);
    followupService.createExtendedDue();
    assertThat(task("CONTRACT_" + type, id)).containsEntry("status", "TODO");
    assertThat(taskDate("CONTRACT_" + type, id)).isEqualTo(today().plusDays(9));
  }

  @Test
  void 직접_등록한_계약의_지난_회차는_업무로_남긴다() throws Exception {
    long id =
        create(property, sale(ownerMembership, today(), ""), ownerCookie)
            .get("contractId")
            .longValue();

    schedule(id, "BALANCE", 1, today().minusDays(3), 50_000_000);

    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "TODO");
    assertThat(taskDate("CONTRACT_BALANCE", id)).isEqualTo(today().minusDays(3));
  }
}
