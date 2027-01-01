package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.contract.service.ContractFollowupService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ContractMaturityBatchIntegrationTest extends ContractIntegrationTestBase {

  private static final String HAND_OVER =
      "UPDATE contract SET managing_membership_id = ?, version = version + 1 WHERE id = ?";

  @Autowired private ContractFollowupService followupService;
  @Autowired private ContractExpiryNoticeService noticeService;
  @Autowired private PlatformTransactionManager transactionManager;

  private TestData.Staff agent;
  private long agentMembership;
  private int sequence;

  @BeforeEach
  void addAgent() {
    agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    agentMembership = agent.membership().getId();
  }

  private long endingIn(long manager, long daysLeft) throws Exception {
    sequence++;
    long propertyId =
        addressedProperty(ownerCookie, "만기 매물" + sequence, "서울시 마포구 합정동 " + (200 + sequence));
    long id =
        create(
                propertyId,
                jeonse(manager, today(), today().minusDays(5), today().plusYears(2), ""),
                ownerCookie)
            .get("contractId")
            .longValue();
    jdbcTemplate.update(
        "UPDATE contract SET lease_end_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(daysLeft)),
        id);
    return id;
  }

  private Map<String, Object> maturityTask(long contractId) {
    return jdbcTemplate.queryForMap(
        "SELECT status, due_date, assignee_membership_id FROM task WHERE source_type ="
            + " 'CONTRACT_MATURITY' AND source_id = ?",
        contractId);
  }

  private long maturityTasks(long contractId) {
    return longValue(
        "SELECT count(*) FROM task WHERE source_type = 'CONTRACT_MATURITY' AND source_id = ?",
        contractId);
  }

  private long noticesOf(long contractId, TestData.Staff staff) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
            + " target_id = ? AND recipient_user_id = ?",
        contractId,
        staff.user().getId());
  }

  private String noticeJob(long contractId, String column) {
    return text(
        "SELECT " + column + " FROM system_job_run WHERE idempotency_key = ?",
        "contract-expiry-notice:" + contractId + ":D7");
  }

  private int whileHandingOver(Callable<Integer> batch, String change, Object... args)
      throws Exception {
    LockWaits.Lock members = LockWaits.Lock.advisory("office-members:" + officeId);
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<Integer> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    members.hold(jdbcTemplate);
                    jdbcTemplate.queryForList(
                        "SELECT id FROM office_membership WHERE id = ? FOR UPDATE",
                        agentMembership);
                    Future<Integer> submitted = pool.submit(batch);
                    LockWaits.awaitWaiter(jdbcTemplate, submitted, members);
                    jdbcTemplate.update(change, args);
                    return submitted;
                  });
      return running.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private long partyOf(long contractId) {
    return longValue(
        "SELECT min(id) FROM contract_party WHERE contract_id = ? AND side = 'SELLER_LANDLORD'",
        contractId);
  }

  private String feeOf(long contractId) {
    return "{\"payerType\":\"SELLER_LANDLORD\",\"payerPartyId\":"
        + partyOf(contractId)
        + ",\"agreedFeeAmount\":1000000,\"vatIncluded\":false,\"supplyAmount\":1000000,"
        + "\"taxAmount\":0,\"totalAmount\":1000000,\"billedAt\":\""
        + today()
        + "T00:00:00+09:00\"}";
  }

  private static String statusTo(String status) {
    return "{\"toStatus\":\""
        + status
        + "\",\"reason\":\"상태 변경\",\"effectiveAt\":\""
        + today().atStartOfDay(KST).toOffsetDateTime()
        + "\"}";
  }

  private RequestBuilder write(String kind, long id, Cookie cookie) throws Exception {
    String url = "/api/contracts/" + id;
    String money = "\"actualDate\":\"" + today() + "\"}";
    return switch (kind) {
      case "지급 입력" -> {
        long schedule =
            longValue(
                "INSERT INTO contract_payment_schedule (contract_id, installment_type,"
                    + " sequence_no, scheduled_date, scheduled_amount) VALUES (?, 'INTERIM', 1, ?,"
                    + " 50000000) RETURNING id",
                id,
                Date.valueOf(today()));
        yield jsonPostAs(
            "/api/payment-schedules/" + schedule + "/transactions",
            "{\"actualAmount\":50000000," + money,
            cookie);
      }
      case "보수 등록" -> jsonPostAs(url + "/fees", feeOf(id), cookie);
      case "보수 수납" -> {
        long fee =
            AuthFlowSupport.json(
                    mockMvc
                        .perform(jsonPostAs(url + "/fees", feeOf(id), ownerCookie))
                        .andExpect(status().isCreated())
                        .andReturn())
                .get("feeId")
                .longValue();
        yield jsonPostAs(
            "/api/contract-fees/" + fee + "/transactions",
            "{\"transactionType\":\"RECEIPT\",\"amount\":300000," + money,
            cookie);
      }
      case "정정" -> {
        var body = correctionOf(id);
        body.put("depositAmount", 310_000_000);
        yield jsonPostAs(url + "/corrections", body.toString(), cookie)
            .header("If-Match", contractVersion(id));
      }
      case "계약 상태" ->
          jsonPatchAs(url + "/status", statusTo("CANCELLED"), cookie, contractVersion(id));
      case "잔금 상태" ->
          jsonPatchAs(
              url + "/settlement-status", statusTo("COMPLETE"), cookie, contractVersion(id));
      default -> throw new IllegalArgumentException(kind);
    };
  }

  @ParameterizedTest
  @CsvSource({"지급 입력,201", "보수 등록,201", "보수 수납,201", "정정,409", "계약 상태,409", "잔금 상태,409"})
  void 기능이_꺼져_있어도_계약_쓰기는_담당자_인계를_기다렸다가_바뀐_계약에_처리한다(String kind, int expected) throws Exception {
    long id = endingIn(agentMembership, 60);
    RequestBuilder request = write(kind, id, cookieOf(agent));

    int result =
        whileHandingOver(
            () -> mockMvc.perform(request).andReturn().getResponse().getStatus(),
            HAND_OVER,
            ownerMembership,
            id);

    assertThat(result).isEqualTo(expected);
    assertThat(longValue("SELECT managing_membership_id FROM contract WHERE id = ?", id))
        .isEqualTo(ownerMembership);
  }

  @Test
  void 오래전에_만기가_지난_계약도_만기_업무를_만들고_빠지면_배치가_다시_만든다() throws Exception {
    LocalDate end = LocalDate.of(1967, 1, 1);
    long id = createJeonse(property, LocalDate.of(1965, 1, 1), end);
    assertThat(maturityTask(id))
        .containsEntry("status", "TODO")
        .containsEntry("due_date", Date.valueOf(end));

    jdbcTemplate.update(
        "DELETE FROM task WHERE source_type = 'CONTRACT_MATURITY' AND source_id = ?", id);

    assertThat(followupService.createDue()).isEqualTo(1);
    assertThat(maturityTask(id)).containsEntry("due_date", Date.valueOf(end));
  }

  private int runWhile(LockWaits.Lock held, Callable<Integer> batch) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      return new TransactionTemplate(transactionManager)
          .execute(
              tx -> {
                held.hold(jdbcTemplate);
                try {
                  return pool.submit(batch).get(60, TimeUnit.SECONDS);
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
    } finally {
      pool.shutdownNow();
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 7})
  void 다른_작업이_계약을_잠그고_있어도_만기_알림은_기다리지_않고_보낸다(long daysLeft) throws Exception {
    long id = endingIn(ownerMembership, daysLeft);

    assertThat(runWhile(LockWaits.Lock.row("contract", id), noticeService::publishDue))
        .isEqualTo(1);

    assertThat(noticesOf(id, owner)).isEqualTo(1);
    assertThat(noticeJob(id, "status")).isEqualTo("SUCCESS");
  }

  @Test
  void 기능이_꺼져_있으면_만기_업무와_만기_알림은_구성원_잠금을_기다리지_않는다() throws Exception {
    long id = endingIn(ownerMembership, 7);
    jdbcTemplate.update(
        "DELETE FROM task WHERE source_type = 'CONTRACT_MATURITY' AND source_id = ?", id);
    LockWaits.Lock members = LockWaits.Lock.advisory("office-members:" + officeId);

    assertThat(runWhile(members, followupService::createDue)).isEqualTo(1);
    assertThat(runWhile(members, noticeService::publishDue)).isEqualTo(1);

    assertThat(maturityTasks(id)).isEqualTo(1);
    assertThat(noticesOf(id, owner)).isEqualTo(1);
  }

  @Test
  void 오래된_보수를_입력해도_사무소가_생기기_전_달의_결산은_기다리지_않는다() throws Exception {
    long id = endingIn(ownerMembership, 60);
    LocalDate billed = today().minusYears(20);
    RequestBuilder request =
        jsonPostAs(
            "/api/contracts/" + id + "/fees",
            feeOf(id).replace(today() + "T00", billed + "T00"),
            ownerCookie);
    var pool = Executors.newSingleThreadExecutor();
    try {
      int result =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    LockWaits.Lock.advisory("settlement:" + officeId + ":" + YearMonth.from(billed))
                        .hold(jdbcTemplate);
                    try {
                      return pool.submit(
                              () -> mockMvc.perform(request).andReturn().getResponse().getStatus())
                          .get(60, TimeUnit.SECONDS);
                    } catch (Exception e) {
                      throw new IllegalStateException(e);
                    }
                  });
      assertThat(result).isEqualTo(201);
    } finally {
      pool.shutdownNow();
    }
  }
}
