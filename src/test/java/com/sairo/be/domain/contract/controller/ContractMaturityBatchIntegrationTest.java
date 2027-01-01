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
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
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

  @Test
  void 담당자_인계와_겹친_만기_업무_배치는_인계를_기다렸다가_새_담당자로_만든다() throws Exception {
    long id = endingIn(agentMembership, 60);

    int done = whileHandingOver(followupService::createDue, HAND_OVER, ownerMembership, id);

    assertThat(done).isEqualTo(1);
    assertThat(maturityTask(id))
        .containsEntry("status", "TODO")
        .containsEntry("assignee_membership_id", ownerMembership);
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
  void 만기_업무를_만들지_못한_계약이_있어도_나머지_계약은_만들고_다음에_다시_만든다() throws Exception {
    long broken = endingIn(ownerMembership, 60);
    long next = endingIn(ownerMembership, 50);
    jdbcTemplate.execute(
        "CREATE FUNCTION reject_maturity_task() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF"
            + " NEW.source_id = "
            + broken
            + " THEN RAISE EXCEPTION 'rejected'; END IF; RETURN NEW; END $$");
    jdbcTemplate.execute(
        "CREATE TRIGGER reject_maturity_task BEFORE INSERT ON task FOR EACH ROW EXECUTE FUNCTION"
            + " reject_maturity_task()");
    try {
      assertThat(followupService.createDue()).isEqualTo(1);
    } finally {
      jdbcTemplate.execute("DROP TRIGGER reject_maturity_task ON task");
      jdbcTemplate.execute("DROP FUNCTION reject_maturity_task()");
    }
    assertThat(maturityTasks(broken)).isZero();
    assertThat(maturityTasks(next)).isEqualTo(1);
    assertThat(
            longValue("SELECT count(*) FROM contract_followup_task WHERE contract_id = ?", broken))
        .isZero();

    assertThat(followupService.createDue()).isEqualTo(1);
    assertThat(maturityTasks(broken)).isEqualTo(1);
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

  @ParameterizedTest
  @CsvSource({"31 minutes,1,SUCCESS", "29 minutes,0,RUNNING"})
  void 보내다_멈춘_만기_알림은_30분이_지나야_다시_보낸다(String age, int sent, String status) throws Exception {
    long id = endingIn(ownerMembership, 7);
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, office_id, idempotency_key, status, scheduled_at,"
            + " started_at) VALUES ('contract-expiry-notice', ?, ?, 'RUNNING', now(), now() -"
            + " ?::interval)",
        officeId,
        "contract-expiry-notice:" + id + ":D7",
        age);

    assertThat(noticeService.publishDue()).isEqualTo(sent);
    assertThat(noticeService.publishDue()).isZero();

    assertThat(noticesOf(id, owner)).isEqualTo(sent);
    assertThat(noticeJob(id, "status")).isEqualTo(status);
  }

  @Test
  void 만기_알림을_보내는_중에_담당자가_바뀌면_새_담당자에게만_보낸다() throws Exception {
    TestData.Staff successor = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long id = endingIn(agentMembership, 7);

    int sent =
        whileHandingOver(noticeService::publishDue, HAND_OVER, successor.membership().getId(), id);

    assertThat(sent).isEqualTo(1);
    assertThat(noticesOf(id, agent)).isZero();
    assertThat(noticesOf(id, successor)).isEqualTo(1);
    assertThat(noticesOf(id, owner)).isEqualTo(1);
  }

  @Test
  void 만기_알림을_보내는_중에_담당자가_중개보조원이_되면_대표에게만_보낸다() throws Exception {
    long id = endingIn(agentMembership, 7);

    int sent =
        whileHandingOver(
            noticeService::publishDue,
            "UPDATE office_membership SET role = 'DEPUTY' WHERE id = ?",
            agentMembership);

    assertThat(sent).isEqualTo(1);
    assertThat(noticesOf(id, agent)).isZero();
    assertThat(noticesOf(id, owner)).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "contract_status = 'CANCELLED'",
        "lease_end_date = lease_end_date + 1",
        "duplicate_excluded_at = now(), duplicate_exclusion_reason = '중복 입력',"
            + " duplicate_excluded_by_membership_id = managing_membership_id,"
            + " duplicate_of_contract_id = (SELECT max(o.id) FROM contract o WHERE o.office_id ="
            + " contract.office_id AND o.id <> contract.id)"
      })
  void 만기_알림을_보내는_중에_계약이_바뀌면_보내지_않는다(String change) throws Exception {
    endingIn(ownerMembership, 400);
    long id = endingIn(agentMembership, 7);

    int sent =
        whileHandingOver(
            noticeService::publishDue, "UPDATE contract SET " + change + " WHERE id = ?", id);

    assertThat(sent).isZero();
    assertThat(noticesOf(id, agent)).isZero();
    assertThat(noticesOf(id, owner)).isZero();
    assertThat(noticeJob(id, "status")).isEqualTo("FAILED");
    assertThat(noticeJob(id, "error_code")).isEqualTo("TARGET_CHANGED");
  }

  private int publishWhile(LockWaits.Lock held) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      return new TransactionTemplate(transactionManager)
          .execute(
              tx -> {
                held.hold(jdbcTemplate);
                try {
                  return pool.submit(noticeService::publishDue).get(60, TimeUnit.SECONDS);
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

    assertThat(publishWhile(LockWaits.Lock.row("contract", id))).isEqualTo(1);

    assertThat(noticesOf(id, owner)).isEqualTo(1);
    assertThat(noticeJob(id, "status")).isEqualTo("SUCCESS");
  }

  @Test
  void 구성원_잠금이_끝까지_풀리지_않으면_만기_당일분만_보내고_나머지는_다음_실행에서_보낸다(CapturedOutput output) throws Exception {
    long held = endingIn(ownerMembership, 7);
    long lastDay = endingIn(ownerMembership, 0);
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    Cookie otherCookie = cookieOf(other);
    long next =
        create(
                addressedProperty(otherCookie, "다른 사무소 매물", "서울시 마포구 합정동 900"),
                jeonse(
                    other.membership().getId(),
                    today(),
                    today().minusDays(5),
                    today().plusDays(7),
                    ""),
                otherCookie)
            .get("contractId")
            .longValue();

    int sent = publishWhile(LockWaits.Lock.advisory("office-members:" + officeId));

    assertThat(sent).isEqualTo(2);
    assertThat(noticesOf(held, owner)).isZero();
    assertThat(noticesOf(next, other)).isEqualTo(1);
    assertThat(noticesOf(lastDay, owner)).isEqualTo(1);
    assertThat(noticeJob(lastDay, "status")).isEqualTo("SUCCESS");
    assertThat(noticeJob(held, "status")).isEqualTo("FAILED");
    assertThat(noticeJob(held, "error_code")).isEqualTo("TARGET_LOCKED");
    assertThat(output).contains("만기 알림을 보내지 못했습니다. count=1");

    assertThat(noticeService.publishDue()).isEqualTo(1);
    assertThat(noticesOf(held, owner)).isEqualTo(1);
    assertThat(noticesOf(lastDay, owner)).isEqualTo(1);
  }

  @Test
  void 만기_알림을_보내는_중에_알림_기간이_바뀌면_바뀐_기간을_따른다() throws Exception {
    long id = endingIn(ownerMembership, 4);

    int sent =
        whileHandingOver(
            noticeService::publishDue,
            "UPDATE office SET expiry_notice_lead_days = '{1}' WHERE id = ?",
            officeId);

    assertThat(sent).isZero();
    assertThat(noticesOf(id, owner)).isZero();
    assertThat(noticeJob(id, "error_code")).isEqualTo("SETTING_CHANGED");
  }

  @ParameterizedTest
  @CsvSource({"INSERT,NEW.status = 'RUNNING'", "UPDATE,NEW.status <> 'RUNNING'"})
  void 한_계약의_실행_기록을_남기지_못해도_나머지_만기_알림은_보낸다(String event, String condition) throws Exception {
    long broken = endingIn(ownerMembership, 7);
    long next = endingIn(ownerMembership, 7);
    jdbcTemplate.execute(
        "CREATE FUNCTION reject_notice_job() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF"
            + " NEW.idempotency_key = 'contract-expiry-notice:"
            + broken
            + ":D7' AND "
            + condition
            + " THEN RAISE EXCEPTION 'rejected'; END IF; RETURN NEW; END $$");
    jdbcTemplate.execute(
        "CREATE TRIGGER reject_notice_job BEFORE "
            + event
            + " ON system_job_run FOR EACH ROW EXECUTE FUNCTION reject_notice_job()");
    try {
      assertThat(noticeService.publishDue()).isEqualTo(1);
    } finally {
      jdbcTemplate.execute("DROP TRIGGER reject_notice_job ON system_job_run");
      jdbcTemplate.execute("DROP FUNCTION reject_notice_job()");
    }
    assertThat(noticesOf(broken, owner)).isZero();
    assertThat(noticesOf(next, owner)).isEqualTo(1);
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
