package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ContractScheduleActivationIntegrationTest extends ContractIntegrationTestBase {

  @DynamicPropertySource
  static void startToday(DynamicPropertyRegistry registry) {
    registry.add("sairo.contract.followup-extended-enabled", () -> "true");
    registry.add("sairo.contract.followup-extended-from", () -> today().toString());
  }

  @Autowired private ContractFollowupService followupService;
  @Autowired private ContractScheduleNoticeService noticeService;

  private long schedule(long contractId, String type, int sequence, LocalDate date, long amount)
      throws Exception {
    return post(
            "/api/contracts/" + contractId + "/payment-schedules",
            "{\"installmentType\":\""
                + type
                + "\",\"sequenceNo\":"
                + sequence
                + ",\"scheduledDate\":\""
                + date
                + "\",\"scheduledAmount\":"
                + amount
                + "}")
        .get("scheduleId")
        .longValue();
  }

  private void pay(long scheduleId, long amount) throws Exception {
    post(
        "/api/payment-schedules/" + scheduleId + "/transactions",
        "{\"actualAmount\":" + amount + ",\"actualDate\":\"" + today() + "\"}");
  }

  private JsonNode post(String url, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs(url, body, ownerCookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private Map<String, Object> task(String type, long contractId) {
    List<Map<String, Object>> rows =
        jdbcTemplate.queryForList(
            "SELECT status, due_date FROM task WHERE source_type = ? AND source_id = ?",
            type,
            contractId);
    assertThat(rows).hasSizeLessThanOrEqualTo(1);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private JsonNode planned(long contractId, String kind) throws Exception {
    for (JsonNode item :
        getJson("/api/contracts/" + contractId + "/followup-plan", ownerCookie).get("items")) {
      if (kind.equals(item.get("kind").asString())) {
        return item;
      }
    }
    return null;
  }

  private List<String> notices(long contractId) {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE notification_type = 'CONTRACT_SCHEDULE_DUE' AND"
            + " target_id = ? ORDER BY id",
        String.class,
        contractId);
  }

  private void balanceTaskAsBefore(long contractId, LocalDate date) {
    jdbcTemplate.update(
        "UPDATE task SET status = 'TODO', completed_at = NULL, due_date = ? WHERE source_type ="
            + " 'CONTRACT_BALANCE' AND source_id = ?",
        Date.valueOf(date),
        contractId);
  }

  @Test
  void 이미_잔금을_모두_낸_계약은_상태가_미정이어도_끝난_것으로_본다() throws Exception {
    LocalDate date = today().plusDays(7);
    long id = createJeonse(property, date, today().plusYears(2));
    pay(schedule(id, "BALANCE", 1, date, 60_000_000), 60_000_000);
    jdbcTemplate.update(
        "DELETE FROM contract_status_history WHERE contract_id = ? AND track = 'SETTLEMENT'", id);
    jdbcTemplate.update("UPDATE contract SET settlement_status = 'UNDECIDED' WHERE id = ?", id);
    balanceTaskAsBefore(id, date);

    assertThat(planned(id, "BALANCE").get("state").asString()).isEqualTo("DONE");
    followupService.createExtendedDue();
    noticeService.publishDue();

    assertThat(task("CONTRACT_BALANCE", id)).containsEntry("status", "DONE");
    assertThat(notices(id)).hasSize(1).allMatch(message -> message.contains("입주 예정일"));
    assertThat(text("SELECT settlement_status FROM contract WHERE id = ?", id))
        .isEqualTo("UNDECIDED");
  }

  @Test
  void 계약_잔금일로_남아_있던_업무는_더_이른_미지급_회차로_옮긴다() throws Exception {
    long id = createJeonse(property, today().plusDays(30), today().plusYears(2));
    schedule(id, "BALANCE", 1, today().plusDays(7), 60_000_000);
    balanceTaskAsBefore(id, today().plusDays(30));

    assertThat(followupService.createExtendedDue()).isEqualTo(1);
    assertThat(followupService.createExtendedDue()).isZero();
    noticeService.publishDue();

    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(7)));
    assertThat(planned(id, "BALANCE").get("dueDate").asString())
        .isEqualTo(today().plusDays(7).toString());
    assertThat(notices(id)).hasSize(1).allMatch(message -> message.contains("잔금 예정일이 7일"));
  }

  @Test
  void 켠_날보다_지난_미지급_회차는_업무도_알림도_만들지_않고_다음_회차만_따른다() throws Exception {
    long id = createJeonse(property, today().minusDays(400), today().plusYears(2));
    schedule(id, "INTERIM", 1, today().minusDays(390), 50_000_000);
    schedule(id, "BALANCE", 1, today().minusDays(380), 50_000_000);

    assertThat(followupService.createExtendedDue()).isZero();
    assertThat(noticeService.publishDue()).isZero();
    assertThat(task("CONTRACT_INTERIM", id)).isNull();
    assertThat(task("CONTRACT_BALANCE", id)).isNull();
    assertThat(task("CONTRACT_MOVE_IN", id)).isNull();
    assertThat(planned(id, "INTERIM").get("state").asString()).isEqualTo("OVERDUE");

    schedule(id, "INTERIM", 2, today().plusDays(1), 50_000_000);

    assertThat(task("CONTRACT_INTERIM", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(1)));
    assertThat(noticeService.publishDue()).isEqualTo(1);
    assertThat(notices(id)).allMatch(message -> message.contains("중도금 2차 예정일이 1일"));
  }

  @Test
  void 켜기_전부터_있던_지난_잔금_업무는_그대로_둔다() throws Exception {
    long id = createJeonse(property, today().plusDays(3), today().plusYears(2));
    LocalDate passed = today().minusDays(20);
    jdbcTemplate.update(
        "UPDATE contract SET balance_due_date = ? WHERE id = ?", Date.valueOf(passed), id);
    balanceTaskAsBefore(id, passed);

    assertThat(followupService.createExtendedDue()).isZero();

    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(passed));
  }

  @Test
  void 켜기_전_회차만_미지급이면_일정도_업무와_같은_계약_잔금일을_보여_준다() throws Exception {
    long id = createJeonse(property, today().plusDays(10), today().plusYears(2));
    schedule(id, "BALANCE", 1, today().minusDays(5), 50_000_000);

    assertThat(task("CONTRACT_BALANCE", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today().plusDays(10)));
    assertThat(planned(id, "BALANCE").get("dueDate").asString())
        .isEqualTo(today().plusDays(10).toString());
    assertThat(planned(id, "BALANCE").get("state").asString()).isEqualTo("UPCOMING");
  }

  private void endsOn(long contractId, LocalDate date) {
    jdbcTemplate.update(
        "UPDATE contract SET lease_end_date = ? WHERE id = ?", Date.valueOf(date), contractId);
  }

  @Test
  void 켜기_전에_만기가_지난_계약에는_만기_업무를_새로_만들지_않는다() throws Exception {
    long id = createJeonse(property, today().minusDays(400), today().plusYears(2));
    endsOn(id, today().minusDays(1));

    assertThat(followupService.createDue()).isEqualTo(1);
    assertThat(task("CONTRACT_MATURITY", id)).isNull();
    assertThat(followupService.createDue()).isZero();

    endsOn(id, today());
    assertThat(followupService.createDue()).isEqualTo(1);
    assertThat(task("CONTRACT_MATURITY", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(today()));
  }

  @Test
  void 켜기_전부터_있던_지난_만기_업무는_그대로_둔다() throws Exception {
    long id = createJeonse(property, today().minusDays(400), today().plusDays(30));
    assertThat(task("CONTRACT_MATURITY", id)).containsEntry("status", "TODO");
    LocalDate passed = today().minusDays(1);
    endsOn(id, passed);
    jdbcTemplate.update(
        "UPDATE task SET due_date = ? WHERE source_type = 'CONTRACT_MATURITY' AND source_id = ?",
        Date.valueOf(passed),
        id);
    jdbcTemplate.update("DELETE FROM contract_followup_task WHERE contract_id = ?", id);

    assertThat(followupService.createDue()).isEqualTo(1);

    assertThat(task("CONTRACT_MATURITY", id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(passed));
  }
}
