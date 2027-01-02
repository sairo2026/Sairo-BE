package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@IntegrationTest
class ContractScheduleConsistencyIntegrationTest extends ContractIntegrationTestBase {

  private static final int ANY_LEAD = 3_650;

  @DynamicPropertySource
  static void startToday(DynamicPropertyRegistry registry) {
    registry.add("sairo.contract.followup-extended-enabled", () -> "true");
    registry.add("sairo.contract.followup-extended-from", () -> today().toString());
  }

  @Autowired private ContractFollowupService followupService;
  @Autowired private ContractScheduleNoticeService noticeService;
  @Autowired private ContractScheduleRepository schedules;
  @Autowired private PlatformTransactionManager transactionManager;

  private long contractId;
  private final Map<String, Long> scheduleIds = new HashMap<>();
  private final Map<String, Long> payments = new HashMap<>();

  private interface Step {
    void run(ContractScheduleConsistencyIntegrationTest test) throws Exception;
  }

  private record Scenario(String name, boolean beforeSwitch, String expected, Step... steps) {

    @Override
    public String toString() {
      return name;
    }
  }

  private static Scenario after(String name, String expected, Step... steps) {
    return new Scenario(name, false, expected, steps);
  }

  private static Scenario before(String name, String expected, Step... steps) {
    return new Scenario(name, true, expected, steps);
  }

  private static Step lease(int start) {
    return test ->
        test.contractId =
            test.createJeonse(test.property, today().plusDays(start), today().plusYears(2));
  }

  private static Step undatedSale() {
    return test ->
        test.contractId =
            test.create(test.property, sale(test.ownerMembership, today(), ""), test.ownerCookie)
                .get("contractId")
                .longValue();
  }

  private static Step round(String type, int sequence, int offset) {
    return test ->
        test.scheduleIds.put(
            type + sequence,
            test.post(
                    "/api/contracts/" + test.contractId + "/payment-schedules",
                    "{\"installmentType\":\""
                        + type
                        + "\",\"sequenceNo\":"
                        + sequence
                        + ",\"scheduledDate\":\""
                        + today().plusDays(offset)
                        + "\",\"scheduledAmount\":50000000}")
                .get("scheduleId")
                .longValue());
  }

  private static Step pay(String round, long amount) {
    return test -> test.payments.put(round, test.pay(round, amount, ""));
  }

  private static Step fix(String round, long amount) {
    return test ->
        test.payments.put(
            round,
            test.pay(
                round,
                amount,
                ",\"supersedesTransactionId\":"
                    + test.payments.get(round)
                    + ",\"correctionReason\":\"금액 오기록\""));
  }

  private static Step settle(String status) {
    return test ->
        test.mockMvc
            .perform(
                test.jsonPatchAs(
                    "/api/contracts/" + test.contractId + "/settlement-status",
                    "{\"toStatus\":\"" + status + "\",\"reason\":\"현장에서 확인\"}",
                    test.ownerCookie,
                    test.contractVersion(test.contractId)))
            .andExpect(status().isOk());
  }

  private static Step close(String status) {
    return test ->
        test.mockMvc
            .perform(
                test.jsonPatchAs(
                    "/api/contracts/" + test.contractId + "/status",
                    "{\"toStatus\":\""
                        + status
                        + "\",\"reason\":\"합의\",\"effectiveAt\":\""
                        + java.time.OffsetDateTime.now(KST)
                        + "\"}",
                    test.ownerCookie,
                    test.contractVersion(test.contractId)))
            .andExpect(status().isOk());
  }

  private static Step correct(Integer balance, Integer start) {
    return test -> {
      ObjectNode body = test.correctionOf(test.contractId);
      if (balance == null) {
        body.putNull("balanceDueDate");
        body.put("balanceDueDatePendingReason", "잔금일 협의 중");
      } else {
        body.put("balanceDueDate", today().plusDays(balance).toString());
      }
      if (start != null) {
        body.put("leaseStartDate", today().plusDays(start).toString());
      }
      test.mockMvc
          .perform(
              test.jsonPostAs(
                      "/api/contracts/" + test.contractId + "/corrections",
                      body.toString(),
                      test.ownerCookie)
                  .header("If-Match", test.contractVersion(test.contractId)))
          .andExpect(status().isCreated());
    };
  }

  private static Step renew(int start) {
    return test ->
        test.contractId =
            test.post(
                    "/api/contracts/" + test.contractId + "/renew",
                    jeonse(
                        test.ownerMembership,
                        today(),
                        today().plusDays(start),
                        today().plusYears(4),
                        ""))
                .get("contractId")
                .longValue();
  }

  private static Step finishedByHand(String type) {
    return test ->
        assertThat(
                test.jdbcTemplate.update(
                    "UPDATE task SET status = 'DONE', completed_at = now() WHERE source_type ="
                        + " ? AND source_id = ?",
                    "CONTRACT_" + type,
                    test.contractId))
            .isEqualTo(1);
  }

  private static Step stored(String type, int sequence, int offset, long paid) {
    return test -> {
      Long id =
          test.jdbcTemplate.queryForObject(
              "INSERT INTO contract_payment_schedule (contract_id, installment_type, sequence_no,"
                  + " scheduled_date, scheduled_amount) VALUES (?, ?, ?, ?, 50000000) RETURNING id",
              Long.class,
              test.contractId,
              type,
              sequence,
              Date.valueOf(today().plusDays(offset)));
      test.scheduleIds.put(type + sequence, id);
      if (paid > 0) {
        test.jdbcTemplate.update(
            "INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date,"
                + " confirmed_by_membership_id, confirmed_at) VALUES (?, ?, ?, ?, now() -"
                + " interval '1 hour')",
            id,
            paid,
            Date.valueOf(today()),
            test.ownerMembership);
      }
    };
  }

  private static Step balanceTask(String status, Integer offset) {
    return test ->
        test.jdbcTemplate.update(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date, status,"
                + " source_type, source_id, completed_at) VALUES (?, '잔금 예정', ?, ?, ?,"
                + " 'CONTRACT_BALANCE', ?, CASE WHEN ? = 'DONE' THEN now() END)",
            test.officeId,
            test.ownerMembership,
            Date.valueOf(today().plusDays(offset)),
            status,
            test.contractId,
            status);
  }

  private static Step withoutTasks() {
    return test ->
        test.jdbcTemplate.update(
            "DELETE FROM task WHERE source_id = ? AND source_type LIKE 'CONTRACT%'",
            test.contractId);
  }

  private static Step batch() {
    return test -> test.followupService.createExtendedDue();
  }

  static List<Scenario> scenarios() {
    return List.of(
        after("계약 날짜만 있음", "BALANCE=TODO+10 MOVE_IN=TODO+10", lease(10)),
        after(
            "미지급 중도금 두 회차는 가장 이른 회차만 따른다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 2, 5),
            round("INTERIM", 1, 3)),
        after(
            "일부만 낸 회차는 그대로 따른다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, 3),
            round("INTERIM", 2, 5),
            pay("INTERIM1", 20_000_000)),
        after(
            "앞 회차를 내면 다음 회차로 넘어간다",
            "BALANCE=TODO+10 INTERIM=TODO+5 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, 3),
            round("INTERIM", 2, 5),
            pay("INTERIM1", 50_000_000)),
        after(
            "중도금을 모두 내면 끝난다",
            "BALANCE=TODO+10 INTERIM=DONE MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, 3),
            round("INTERIM", 2, 5),
            pay("INTERIM1", 50_000_000),
            pay("INTERIM2", 50_000_000)),
        after(
            "완납을 정정하면 풀린 회차로 돌아간다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, 3),
            round("INTERIM", 2, 5),
            pay("INTERIM1", 50_000_000),
            pay("INTERIM2", 50_000_000),
            fix("INTERIM1", 10_000_000)),
        after(
            "잔금 회차가 있으면 계약 잔금일보다 먼저 따른다",
            "BALANCE=TODO+7 MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            round("BALANCE", 2, 30)),
        after(
            "잔금 앞 회차를 내면 다음 회차로 넘어간다",
            "BALANCE=TODO+30 MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            round("BALANCE", 2, 30),
            pay("BALANCE1", 50_000_000)),
        after(
            "잔금을 모두 내면 끝난다",
            "BALANCE=DONE MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            pay("BALANCE1", 50_000_000)),
        after(
            "잔금 완납을 정정하면 다시 열린다",
            "BALANCE=TODO+7 MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            pay("BALANCE1", 50_000_000),
            fix("BALANCE1", 10_000_000)),
        after(
            "직원이 끝낸 잔금은 회차가 남아도 끝난 것이다",
            "BALANCE=DONE MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            settle("COMPLETE")),
        after(
            "직원이 끝낸 잔금을 되돌리면 다시 열린다",
            "BALANCE=TODO+7 MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            settle("COMPLETE"),
            settle("PARTIAL")),
        after(
            "켜기 전 회차가 남아 있어도 새 회차를 따른다",
            "BALANCE=TODO+10 INTERIM=TODO+1 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, -390),
            round("INTERIM", 2, 1)),
        after(
            "새 회차를 내면 켜기 전 회차로 돌아가지 않고 끝난다",
            "BALANCE=TODO+10 INTERIM=DONE MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, -390),
            round("INTERIM", 2, 1),
            pay("INTERIM2", 50_000_000)),
        after(
            "잔금도 새 회차를 내면 켜기 전 회차로 돌아가지 않는다",
            "BALANCE=DONE",
            lease(-400),
            round("BALANCE", 1, -380),
            round("BALANCE", 2, 5),
            pay("BALANCE2", 50_000_000)),
        after(
            "손으로 끝낸 업무도 더 이른 회차가 생기면 다시 열린다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 2, 5),
            finishedByHand("INTERIM"),
            round("INTERIM", 1, 3)),
        after(
            "손으로 끝낸 2차까지 낸 뒤 1차를 미납으로 정정하면 1차로 다시 열린다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, 3),
            round("INTERIM", 2, 5),
            pay("INTERIM1", 50_000_000),
            finishedByHand("INTERIM"),
            pay("INTERIM2", 50_000_000),
            fix("INTERIM1", 10_000_000)),
        after(
            "날짜가 같은 두 회차도 손으로 끝낸 회차가 아니면 다시 열린다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            round("INTERIM", 1, 3),
            round("INTERIM", 2, 3),
            pay("INTERIM1", 50_000_000),
            finishedByHand("INTERIM"),
            pay("INTERIM2", 50_000_000),
            fix("INTERIM1", 10_000_000)),
        after(
            "잔금도 손으로 끝낸 2차까지 낸 뒤 1차를 정정하면 1차로 다시 열린다",
            "BALANCE=TODO+7 MOVE_IN=TODO+30",
            lease(30),
            round("BALANCE", 1, 7),
            round("BALANCE", 2, 30),
            pay("BALANCE1", 50_000_000),
            finishedByHand("BALANCE"),
            pay("BALANCE2", 50_000_000),
            fix("BALANCE1", 10_000_000)),
        after(
            "날짜를 정정하면 잔금과 입주가 함께 옮겨 간다",
            "BALANCE=TODO+20 MOVE_IN=TODO+21",
            lease(10),
            correct(20, 21)),
        after(
            "잔금일을 미정으로 바꾸면 취소된다",
            "BALANCE=CANCELLED MOVE_IN=TODO+10",
            lease(10),
            correct(null, null)),
        after(
            "잔금일을 미정으로 바꿔도 회차가 있으면 회차를 따른다",
            "BALANCE=TODO+7 MOVE_IN=TODO+10",
            lease(10),
            round("BALANCE", 1, 7),
            correct(null, null)),
        after(
            "켜기 전 날짜로 정정하면 취소된다",
            "BALANCE=CANCELLED MOVE_IN=CANCELLED",
            lease(10),
            correct(-3, -3)),
        after(
            "켜기 전 날짜로 정정했다가 되돌리면 다시 열린다",
            "BALANCE=TODO+8 MOVE_IN=TODO+9",
            lease(10),
            correct(-3, -3),
            correct(8, 9)),
        after(
            "계약을 취소하면 모두 취소된다",
            "BALANCE=CANCELLED INTERIM=CANCELLED MOVE_IN=CANCELLED",
            lease(10),
            round("INTERIM", 1, 3),
            close("CANCELLED")),
        after(
            "계약이 끝나면 끝난 중도금은 두고 나머지는 취소된다",
            "BALANCE=CANCELLED INTERIM=DONE MOVE_IN=CANCELLED",
            lease(10),
            round("INTERIM", 1, 3),
            pay("INTERIM1", 50_000_000),
            close("ENDED")),
        after("재계약에는 입주가 없다", "BALANCE=TODO+800", lease(-5), renew(800)),
        before(
            "켜기 전 완납은 상태가 미정이어도 끝난 것이다",
            "BALANCE=DONE MOVE_IN=TODO+7",
            lease(7),
            withoutTasks(),
            balanceTask("TODO", 7),
            stored("BALANCE", 1, 7, 50_000_000)),
        before(
            "켜기 전 완납을 직원이 되돌리면 다시 열린다",
            "BALANCE=TODO+7 MOVE_IN=TODO+7",
            lease(7),
            withoutTasks(),
            balanceTask("TODO", 7),
            stored("BALANCE", 1, 7, 50_000_000),
            batch(),
            settle("PARTIAL")),
        before(
            "켜기 전에 취소된 잔금 업무도 회차가 있으면 다시 열린다",
            "BALANCE=TODO+7",
            undatedSale(),
            withoutTasks(),
            balanceTask("CANCELLED", 3),
            stored("BALANCE", 1, 7, 0)),
        before(
            "켜기 전 잔금 업무를 더 이른 회차로 옮긴다",
            "BALANCE=TODO+7 MOVE_IN=TODO+30",
            lease(30),
            withoutTasks(),
            balanceTask("TODO", 30),
            stored("BALANCE", 1, 7, 0)),
        before(
            "켜기 전에 끝낸 잔금 업무도 더 이른 회차가 남아 있으면 다시 연다",
            "BALANCE=TODO+7 MOVE_IN=TODO+30",
            lease(30),
            withoutTasks(),
            balanceTask("DONE", 30),
            stored("BALANCE", 1, 7, 0)),
        before(
            "켜기 전 날짜의 회차만 남았으면 계약 잔금일을 따른다",
            "BALANCE=TODO+10 MOVE_IN=TODO+10",
            lease(10),
            withoutTasks(),
            balanceTask("TODO", 10),
            stored("BALANCE", 1, -5, 0)),
        before(
            "켜기 전 중도금 두 회차도 가장 이른 회차만 따른다",
            "BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10",
            lease(10),
            withoutTasks(),
            balanceTask("TODO", 10),
            stored("INTERIM", 1, 3, 0),
            stored("INTERIM", 2, 5, 0)),
        before(
            "켜기 전에 지난 일정은 만들지 않고 있던 업무는 그대로 둔다",
            "BALANCE=TODO-20",
            lease(-20),
            withoutTasks(),
            balanceTask("TODO", -20),
            stored("INTERIM", 1, -10, 0)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("scenarios")
  void 업무와_알림이_언제나_같은_일정을_가리킨다(Scenario scenario) throws Exception {
    for (Step step : scenario.steps()) {
      step.run(this);
    }
    if (scenario.beforeSwitch()) {
      followupService.createExtendedDue();
    }

    assertThat(tasks()).isEqualTo(scenario.expected());
    assertThat(noticeTargets()).isEqualTo(openTasksFromToday());

    assertThat(followupService.createExtendedDue()).isZero();
    assertThat(tasks()).isEqualTo(scenario.expected());

    noticeService.publishDue();
    long due =
        openTasksFromToday().stream()
            .filter(target -> Long.parseLong(target.split("\\+")[1]) <= 7)
            .count();
    assertThat(
            longValue(
                "SELECT count(*) FROM notification WHERE notification_type ="
                    + " 'CONTRACT_SCHEDULE_DUE' AND target_id = ?",
                contractId))
        .isEqualTo(due);
  }

  private void completeByHand(String type) throws Exception {
    Map<String, Object> task =
        jdbcTemplate.queryForMap(
            "SELECT id, version FROM task WHERE source_type = ? AND source_id = ?",
            "CONTRACT_" + type,
            contractId);
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/tasks/" + task.get("id"),
                "{\"status\":\"DONE\"}",
                ownerCookie,
                ((Number) task.get("version")).longValue()))
        .andExpect(status().isOk());
  }

  private String completedAt(String type) {
    return text(
        "SELECT completed_at::text FROM task WHERE source_type = ? AND source_id = ?",
        "CONTRACT_" + type,
        contractId);
  }

  @Test
  void 사람이_끝낸_업무는_날짜를_정정해도_완료와_완료_시각을_그대로_둔다() throws Exception {
    lease(10).run(this);
    completeByHand("BALANCE");
    completeByHand("MOVE_IN");
    String balance = completedAt("BALANCE");
    String moveIn = completedAt("MOVE_IN");

    correct(20, 21).run(this);
    assertThat(followupService.createExtendedDue()).isZero();

    assertThat(tasks()).isEqualTo("BALANCE=DONE MOVE_IN=DONE");
    assertThat(completedAt("BALANCE")).isNotNull().isEqualTo(balance);
    assertThat(completedAt("MOVE_IN")).isNotNull().isEqualTo(moveIn);
  }

  @Test
  void 자동으로_끝난_업무를_사람이_다시_끝내면_사람이_끝낸_업무로_본다() throws Exception {
    lease(30).run(this);
    round("BALANCE", 1, 7).run(this);
    pay("BALANCE1", 50_000_000).run(this);
    assertThat(tasks()).isEqualTo("BALANCE=DONE MOVE_IN=TODO+30");
    fix("BALANCE1", 10_000_000).run(this);
    assertThat(tasks()).isEqualTo("BALANCE=TODO+7 MOVE_IN=TODO+30");
    completeByHand("BALANCE");
    String completed = completedAt("BALANCE");

    fix("BALANCE1", 50_000_000).run(this);
    fix("BALANCE1", 20_000_000).run(this);
    assertThat(followupService.createExtendedDue()).isZero();

    assertThat(tasks()).isEqualTo("BALANCE=DONE MOVE_IN=TODO+30");
    assertThat(completedAt("BALANCE")).isEqualTo(completed);
  }

  private String settlement() {
    return text("SELECT settlement_status FROM contract WHERE id = ?", contractId);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 꺼진_동안_더한_회차가_있으면_자동으로_끝난_잔금을_다시_연다(boolean finishedByHand) throws Exception {
    lease(30).run(this);
    round("BALANCE", 1, 7).run(this);
    if (finishedByHand) {
      completeByHand("BALANCE");
    }
    pay("BALANCE1", 50_000_000).run(this);
    assertThat(settlement()).isEqualTo("COMPLETE");
    stored("BALANCE", 2, 9, 0).run(this);

    assertThat(followupService.createExtendedDue()).isEqualTo(1);

    assertThat(tasks()).isEqualTo("BALANCE=TODO+9 MOVE_IN=TODO+30");
    assertThat(noticeTargets()).isEqualTo(openTasksFromToday());
    assertThat(settlement()).isEqualTo("PARTIAL");
    assertThat(
            text(
                "SELECT change_origin || ' ' || (changed_by_membership_id IS NULL) FROM"
                    + " contract_status_history WHERE contract_id = ? AND track = 'SETTLEMENT'"
                    + " ORDER BY id DESC LIMIT 1",
                contractId))
        .isEqualTo("AUTO true");
    assertThat(followupService.createExtendedDue()).isZero();
  }

  @Test
  void 꺼진_동안_회차를_더해도_직원이_끝낸_잔금은_그대로_둔다() throws Exception {
    lease(30).run(this);
    round("BALANCE", 1, 7).run(this);
    pay("BALANCE1", 20_000_000).run(this);
    settle("COMPLETE").run(this);
    stored("BALANCE", 2, 9, 0).run(this);

    assertThat(followupService.createExtendedDue()).isZero();

    assertThat(tasks()).isEqualTo("BALANCE=DONE MOVE_IN=TODO+30");
    assertThat(settlement()).isEqualTo("COMPLETE");
  }

  @Test
  void 꺼진_동안_끝난_계약에_남은_업무는_배치가_취소한다() throws Exception {
    lease(10).run(this);
    round("INTERIM", 1, 3).run(this);
    jdbcTemplate.update(
        "UPDATE contract SET contract_status = 'CANCELLED' WHERE id = ?", contractId);

    assertThat(followupService.createExtendedDue()).isEqualTo(1);

    assertThat(tasks()).isEqualTo("BALANCE=CANCELLED INTERIM=CANCELLED MOVE_IN=CANCELLED");
    assertThat(followupService.createExtendedDue()).isZero();
  }

  @Test
  void 켜기_전에_사람이_끝낸_업무는_그때_있던_회차가_남아_있어도_다시_열지_않는다() throws Exception {
    lease(30).run(this);
    withoutTasks().run(this);
    stored("BALANCE", 1, 7, 0).run(this);
    balanceTask("DONE", 30).run(this);
    String completed = completedAt("BALANCE");

    followupService.createExtendedDue();

    assertThat(tasks()).isEqualTo("BALANCE=DONE MOVE_IN=TODO+30");
    assertThat(completedAt("BALANCE")).isEqualTo(completed);
  }

  @Test
  void 정정할_때_업무를_열지_못했어도_배치가_미납으로_풀린_회차의_업무를_연다() throws Exception {
    lease(10).run(this);
    round("INTERIM", 1, 3).run(this);
    round("INTERIM", 2, 5).run(this);
    pay("INTERIM1", 50_000_000).run(this);
    completeByHand("INTERIM");
    pay("INTERIM2", 50_000_000).run(this);
    jdbcTemplate.update(
        "INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date,"
            + " supersedes_transaction_id, confirmed_by_membership_id, confirmed_at,"
            + " correction_reason) VALUES (?, 10000000, ?, ?, ?, now(), '금액 오기록')",
        scheduleIds.get("INTERIM1"),
        Date.valueOf(today()),
        payments.get("INTERIM1"),
        ownerMembership);
    assertThat(tasks()).isEqualTo("BALANCE=TODO+10 INTERIM=DONE MOVE_IN=TODO+10");

    assertThat(followupService.createExtendedDue()).isEqualTo(1);

    assertThat(tasks()).isEqualTo("BALANCE=TODO+10 INTERIM=TODO+3 MOVE_IN=TODO+10");
    assertThat(noticeTargets()).isEqualTo(openTasksFromToday());
    completeByHand("INTERIM");
    assertThat(followupService.createExtendedDue()).isZero();
    assertThat(tasks()).isEqualTo("BALANCE=TODO+10 INTERIM=DONE MOVE_IN=TODO+10");
  }

  @Test
  void 손으로_끝낸_회차만_미납으로_정정하면_업무를_끝난_채로_둔다() throws Exception {
    lease(10).run(this);
    round("INTERIM", 1, 3).run(this);
    round("INTERIM", 2, 5).run(this);
    pay("INTERIM1", 50_000_000).run(this);
    completeByHand("INTERIM");
    String completed = completedAt("INTERIM");

    pay("INTERIM2", 50_000_000).run(this);
    fix("INTERIM2", 10_000_000).run(this);
    assertThat(followupService.createExtendedDue()).isZero();

    assertThat(tasks()).isEqualTo("BALANCE=TODO+10 INTERIM=DONE MOVE_IN=TODO+10");
    assertThat(completedAt("INTERIM")).isEqualTo(completed);
  }

  @Test
  void 켜기_전에_사람이_끝낸_업무는_그때의_회차를_모르므로_다시_열지_않는다() throws Exception {
    lease(30).run(this);
    withoutTasks().run(this);
    stored("BALANCE", 1, 7, 0).run(this);
    stored("BALANCE", 2, 9, 0).run(this);
    balanceTask("DONE", 30).run(this);
    jdbcTemplate.update(
        "UPDATE contract_payment_schedule SET created_at = now() - interval '3 days' WHERE"
            + " contract_id = ?",
        contractId);
    jdbcTemplate.update(
        "UPDATE task SET completed_at = now() - interval '2 days' WHERE source_id = ? AND"
            + " source_type = 'CONTRACT_BALANCE'",
        contractId);
    jdbcTemplate.update(
        "INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date,"
            + " confirmed_by_membership_id, confirmed_at) VALUES (?, 50000000, ?, ?, now())",
        scheduleIds.get("BALANCE1"),
        Date.valueOf(today()),
        ownerMembership);

    followupService.createExtendedDue();

    assertThat(tasks()).isEqualTo("BALANCE=DONE MOVE_IN=TODO+30");
  }

  private String tasks() {
    return String.join(
        " ",
        jdbcTemplate.query(
            "SELECT source_type, status, due_date FROM task WHERE source_id = ? AND source_type IN"
                + " ('CONTRACT_BALANCE','CONTRACT_INTERIM','CONTRACT_MOVE_IN') ORDER BY"
                + " source_type",
            (rs, i) ->
                rs.getString(1).substring("CONTRACT_".length())
                    + "="
                    + rs.getString(2)
                    + ("TODO".equals(rs.getString(2))
                        ? offset(rs.getObject(3, LocalDate.class))
                        : ""),
            contractId));
  }

  private TreeSet<String> openTasksFromToday() {
    return new TreeSet<>(
        jdbcTemplate.query(
            "SELECT source_type, due_date FROM task WHERE source_id = ? AND status = 'TODO' AND"
                + " due_date >= ? AND source_type IN"
                + " ('CONTRACT_BALANCE','CONTRACT_INTERIM','CONTRACT_MOVE_IN')",
            (rs, i) ->
                rs.getString(1).substring("CONTRACT_".length())
                    + offset(rs.getObject(2, LocalDate.class)),
            contractId,
            Date.valueOf(today())));
  }

  private TreeSet<String> noticeTargets() {
    TreeSet<String> targets = new TreeSet<>();
    schedules
        .noticeTargets(contractId - 1, contractId, today(), false, ANY_LEAD)
        .forEach(
            target -> assertThat(targets.add(target.kind() + offset(target.dueDate()))).isTrue());
    return targets;
  }

  private static String offset(LocalDate date) {
    return "%+d".formatted(ChronoUnit.DAYS.between(today(), date));
  }

  private long pay(String round, long amount, String extra) throws Exception {
    return post(
            "/api/payment-schedules/" + scheduleIds.get(round) + "/transactions",
            "{\"actualAmount\":" + amount + ",\"actualDate\":\"" + today() + "\"" + extra + "}")
        .get("transactionId")
        .longValue();
  }

  private JsonNode post(String url, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs(url, body, ownerCookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private boolean waitsForUs(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() ="
                      + " ANY (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    return waiting;
  }

  private TestData.Staff managedByAgent() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    contractId =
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
    round("INTERIM", 1, 3).run(this);
    return agent;
  }

  @ParameterizedTest
  @ValueSource(strings = {"대금 입력", "후속업무 제출"})
  void 담당자_인계가_먼저_구성원을_잠가도_서로_기다리다_멈추지_않는다(String other) throws Exception {
    TestData.Staff agent = managedByAgent();
    long membership = agent.membership().getId();
    Cookie agentCookie = cookieOf(agent);
    Callable<Object> work =
        switch (other) {
          case "후속업무 제출" -> submission(agentCookie);
          default ->
              () ->
                  mockMvc
                      .perform(
                          jsonPostAs(
                              "/api/payment-schedules/"
                                  + scheduleIds.get("INTERIM1")
                                  + "/transactions",
                              "{\"actualAmount\":50000000,\"actualDate\":\"" + today() + "\"}",
                              agentCookie))
                      .andReturn()
                      .getResponse()
                      .getStatus();
        };
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Object> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.queryForList(
                        "SELECT pg_advisory_xact_lock(hashtextextended('office-members:"
                            + officeId
                            + "', 0))::text");
                    jdbcTemplate.queryForList(
                        "SELECT id FROM office_membership WHERE id = ? FOR UPDATE", membership);
                    jdbcTemplate.queryForList(
                        "SELECT id FROM app_user WHERE id = ? FOR UPDATE", agent.user().getId());
                    Future<Object> submitted = pool.submit(work);
                    assertThat(waitsForUs(submitted)).isTrue();
                    jdbcTemplate.update(
                        "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
                        ownerMembership,
                        contractId);
                    return submitted;
                  });
      Object result = running.get(60, TimeUnit.SECONDS);
      assertThat(result)
          .isEqualTo(
              switch (other) {
                case "후속업무 제출" -> 200;
                default -> 201;
              });
    } finally {
      pool.shutdownNow();
    }
    assertThat(text("SELECT managing_membership_id::text FROM contract WHERE id = ?", contractId))
        .isEqualTo(String.valueOf(ownerMembership));
  }

  @ParameterizedTest
  @ValueSource(strings = {"업무 배치", "만기 업무 배치", "알림 배치"})
  void 담당자_인계가_먼저_구성원을_잠그면_배치는_기다리지_않고_다음에_새_담당자로_처리한다(String batch) throws Exception {
    TestData.Staff agent = managedByAgent();
    Callable<Integer> work =
        switch (batch) {
          case "업무 배치" -> () -> followupService.createExtendedDue();
          case "만기 업무 배치" -> () -> followupService.createDue();
          default -> () -> noticeService.publishDue();
        };
    if (batch.equals("업무 배치")) {
      withoutTasks().run(this);
    }
    if (batch.equals("만기 업무 배치")) {
      jdbcTemplate.update(
          "UPDATE contract SET lease_end_date = ? WHERE id = ?",
          Date.valueOf(today().plusDays(60)),
          contractId);
    }
    var pool = Executors.newSingleThreadExecutor();
    try {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              tx -> {
                jdbcTemplate.queryForList(
                    "SELECT pg_advisory_xact_lock(hashtextextended('office-members:"
                        + officeId
                        + "', 0))::text");
                jdbcTemplate.queryForList(
                    "SELECT id FROM office_membership WHERE id = ? FOR UPDATE",
                    agent.membership().getId());
                jdbcTemplate.update(
                    "UPDATE contract SET managing_membership_id = ? WHERE id = ?",
                    ownerMembership,
                    contractId);
                try {
                  assertThat(pool.submit(work).get(60, TimeUnit.SECONDS)).isZero();
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
    } finally {
      pool.shutdownNow();
    }

    assertThat(work.call()).isEqualTo(batch.equals("알림 배치") ? 3 : 1);

    assertThat(
            longValue(
                "SELECT count(*) FROM notification WHERE recipient_user_id = ? AND"
                    + " notification_type = 'CONTRACT_SCHEDULE_DUE'",
                agent.user().getId()))
        .isZero();
  }

  private Callable<Object> submission(Cookie cookie) {
    long taskId =
        longValue(
            "INSERT INTO contract_followup_task (contract_id, task_type, submitted) VALUES (?,"
                + " 'D90_FOLLOWUP', false) RETURNING id",
            contractId);
    long version = contractVersion(contractId);
    return () ->
        mockMvc
            .perform(
                jsonPatchAs(
                    "/api/contract-followup-tasks/" + taskId,
                    "{\"submitted\":true}",
                    cookie,
                    version))
            .andReturn()
            .getResponse()
            .getStatus();
  }

  @Test
  void 제출을_기다리는_동안_계약_권한이_없어지면_제출하지_않는다() throws Exception {
    TestData.Staff agent = managedByAgent();
    Callable<Object> work = submission(cookieOf(agent));
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Object> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.queryForList(
                        "SELECT pg_advisory_xact_lock(hashtextextended('office-members:"
                            + officeId
                            + "', 0))::text");
                    Future<Object> submitted = pool.submit(work);
                    assertThat(waitsForUs(submitted)).isTrue();
                    jdbcTemplate.update(
                        "UPDATE office_membership SET role = 'DEPUTY' WHERE id = ?",
                        agent.membership().getId());
                    return submitted;
                  });
      assertThat(running.get(60, TimeUnit.SECONDS)).isEqualTo(403);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            longValue(
                "SELECT count(*) FROM contract_followup_task WHERE contract_id = ? AND submitted",
                contractId))
        .isZero();
  }

  @Test
  void 배치가_계약을_먼저_잠근_동안_담당자를_바꾸면_배치가_끝난_뒤에_넘긴다() throws Exception {
    TestData.Staff agent = managedByAgent();
    long membership = agent.membership().getId();
    withoutTasks().run(this);
    grantStepUp(ownerCookie);
    long version = longValue("SELECT version FROM office_membership WHERE id = ?", membership);
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<Integer>> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    jdbcTemplate.execute("LOCK TABLE task IN SHARE MODE");
                    Future<Integer> batch = pool.submit(() -> followupService.createExtendedDue());
                    assertThat(waitsForUs(batch)).isTrue();
                    Future<Integer> change =
                        pool.submit(
                            () ->
                                mockMvc
                                    .perform(
                                        jsonPatchAs(
                                            "/api/memberships/" + membership + "/role",
                                            "{\"role\":\"DEPUTY\"}",
                                            ownerCookie,
                                            version))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus());
                    assertThat(waitsForAnother()).isTrue();
                    return List.of(batch, change);
                  });
      assertThat(running.get(0).get(60, TimeUnit.SECONDS)).isEqualTo(1);
      assertThat(running.get(1).get(60, TimeUnit.SECONDS)).isEqualTo(200);
    } finally {
      pool.shutdownNow();
    }
    assertThat(
            longValue(
                "SELECT count(*) FROM task WHERE source_id = ? AND source_type LIKE 'CONTRACT%' AND"
                    + " assignee_membership_id = ?",
                contractId, ownerMembership))
        .isEqualTo(3);
  }

  private boolean waitsForAnother() {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting; i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT count(DISTINCT pid) >= 2 FROM pg_locks WHERE NOT granted",
                  Boolean.class));
    }
    return waiting;
  }
}
