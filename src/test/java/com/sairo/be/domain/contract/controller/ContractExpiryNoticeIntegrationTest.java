package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ContractExpiryNoticeIntegrationTest extends ContractIntegrationTestBase {

  @Autowired private ContractExpiryNoticeService noticeService;

  private int sequence;

  private long contractEndingIn(long managerMembership, long daysLeft) throws Exception {
    sequence++;
    long propertyId =
        addressedProperty(ownerCookie, "만기 매물" + sequence, "서울시 마포구 합정동 " + (100 + sequence));
    long id =
        create(
                propertyId,
                jeonse(managerMembership, today(), today().minusDays(5), today().plusYears(2), ""),
                ownerCookie)
            .get("contractId")
            .longValue();
    setEnd(id, daysLeft);
    return id;
  }

  private void setEnd(long contractId, long daysLeft) {
    jdbcTemplate.update(
        "UPDATE contract SET lease_end_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(daysLeft)),
        contractId);
  }

  private long notices(long contractId) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
            + " target_id = ?",
        contractId);
  }

  private long noticesOf(long contractId, long userId) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
            + " target_id = ? AND recipient_user_id = ?",
        contractId,
        userId);
  }

  private JsonNode notificationItems(Cookie cookie) throws Exception {
    return getJson("/api/notifications", cookie).get("items");
  }

  @ParameterizedTest
  @CsvSource({
    "91,false,",
    "90,true,90일 남았습니다",
    "31,true,31일 남았습니다",
    "30,true,30일 남았습니다",
    "8,true,8일 남았습니다",
    "7,true,7일 남았습니다",
    "1,true,1일 남았습니다",
    "0,true,오늘입니다",
    "-1,false,"
  })
  void 만기까지_남은_일수가_단계_경계에_들어오면_알림을_만든다(long daysLeft, boolean created, String phrase)
      throws Exception {
    long id = contractEndingIn(ownerMembership, daysLeft);

    noticeService.publishDue();

    assertThat(notices(id)).isEqualTo(created ? 1 : 0);
    if (created) {
      String message =
          text(
              "SELECT message FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
                  + " target_id = ?",
              id);
      assertThat(message).startsWith("만기 매물").endsWith(phrase).doesNotContain("김임대", "이임차");
    }
  }

  @Test
  void 알림함_목록은_계약을_이동_대상으로_내려주고_이메일_전달_행을_만들지_않는다() throws Exception {
    long id = contractEndingIn(ownerMembership, 30);

    noticeService.publishDue();

    JsonNode items = notificationItems(ownerCookie);
    assertThat(items.size()).isEqualTo(1);
    assertThat(items.get(0).get("type").asString()).isEqualTo("CONTRACT_EXPIRY");
    assertThat(items.get(0).get("targetType").asString()).isEqualTo("CONTRACT");
    assertThat(items.get(0).get("targetId").longValue()).isEqualTo(id);
    assertThat(items.get(0).get("read").booleanValue()).isFalse();
    assertThat(items.get(0).get("message").asString()).endsWith("30일 남았습니다");
    assertThat(
            longValue(
                "SELECT count(*) FROM notification_delivery d JOIN notification n ON n.id ="
                    + " d.notification_id WHERE n.notification_type = 'CONTRACT_EXPIRY'"))
        .isZero();
  }

  @Test
  void 같은_계약의_같은_단계는_다시_실행해도_한_번만_만들고_다음_단계에서_새로_만든다() throws Exception {
    long id = contractEndingIn(ownerMembership, 90);

    noticeService.publishDue();
    noticeService.publishDue();
    assertThat(notices(id)).isEqualTo(1);

    setEnd(id, 60);
    noticeService.publishDue();
    assertThat(notices(id)).isEqualTo(1);

    setEnd(id, 30);
    noticeService.publishDue();
    noticeService.publishDue();
    assertThat(notices(id)).isEqualTo(2);

    setEnd(id, 7);
    noticeService.publishDue();
    noticeService.publishDue();
    assertThat(notices(id)).isEqualTo(3);

    setEnd(id, 0);
    noticeService.publishDue();
    assertThat(notices(id)).isEqualTo(3);
  }

  @Test
  void 늦게_등록된_계약은_현재_단계를_한_번만_받는다() throws Exception {
    long id = contractEndingIn(ownerMembership, 20);

    noticeService.publishDue();
    noticeService.publishDue();

    assertThat(notices(id)).isEqualTo(1);
    assertThat(
            text(
                "SELECT message FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
                    + " target_id = ?",
                id))
        .endsWith("20일 남았습니다");
  }

  @Test
  void 담당_중개사와_대표에게_각각_한_건이고_같은_사람이면_한_건이다() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long agentManaged = contractEndingIn(agent.membership().getId(), 7);
    long ownerManaged = contractEndingIn(ownerMembership, 7);

    noticeService.publishDue();

    assertThat(notices(agentManaged)).isEqualTo(2);
    assertThat(noticesOf(agentManaged, agent.user().getId())).isEqualTo(1);
    assertThat(noticesOf(agentManaged, owner.user().getId())).isEqualTo(1);
    assertThat(noticesOf(agentManaged, deputy.user().getId())).isZero();
    assertThat(notices(ownerManaged)).isEqualTo(1);
    assertThat(noticesOf(ownerManaged, owner.user().getId())).isEqualTo(1);
    assertThat(notificationItems(cookieOf(agent)).size()).isEqualTo(1);
    assertThat(notificationItems(ownerCookie).size()).isEqualTo(2);
    assertThat(notificationItems(cookieOf(deputy)).size()).isZero();
  }

  @Test
  void 종료와_해지된_계약과_만기일이_없는_매매는_알림을_만들지_않는다() throws Exception {
    long ended = contractEndingIn(ownerMembership, 10);
    long terminated = contractEndingIn(ownerMembership, 10);
    long cancelled = contractEndingIn(ownerMembership, 10);
    jdbcTemplate.update("UPDATE contract SET contract_status = 'ENDED' WHERE id = ?", ended);
    jdbcTemplate.update(
        "UPDATE contract SET contract_status = 'TERMINATED' WHERE id = ?", terminated);
    jdbcTemplate.update(
        "UPDATE contract SET contract_status = 'CANCELLED' WHERE id = ?", cancelled);
    long saleProperty = addressedProperty(ownerCookie, "매매 매물", "서울시 마포구 합정동 3");
    long sale =
        create(saleProperty, sale(ownerMembership, today(), ""), ownerCookie)
            .get("contractId")
            .longValue();

    noticeService.publishDue();

    assertThat(notices(ended)).isZero();
    assertThat(notices(terminated)).isZero();
    assertThat(notices(cancelled)).isZero();
    assertThat(notices(sale)).isZero();
  }

  @Test
  void 홈_후속업무_응답은_계약_ID를_담는다() throws Exception {
    long near = createJeonse(property, today().minusDays(5), today().plusDays(60));
    long other = contractEndingIn(ownerMembership, 40);
    jdbcTemplate.update(
        "INSERT INTO contract_followup_task (contract_id, task_type, submitted, created_at)"
            + " VALUES (?, 'D90_FOLLOWUP', false, now())",
        other);

    JsonNode followups = getJson("/api/home", ownerCookie).get("openFollowupTasks");

    assertThat(followups.size()).isEqualTo(2);
    Set<Long> contractIds = new HashSet<>();
    for (JsonNode item : followups) {
      contractIds.add(item.get("contractId").longValue());
    }
    assertThat(contractIds).containsExactlyInAnyOrder(near, other);
  }

  private static final String POLICY = "/api/offices/current/expiry-notice-policy";

  private org.springframework.test.web.servlet.ResultActions putPolicy(String body, Cookie cookie)
      throws Exception {
    return mockMvc.perform(jsonPutAs(POLICY, body, cookie, null));
  }

  @Test
  void 사무소가_정한_기간으로_알림을_만들고_기본값으로_되돌릴_수_있다() throws Exception {
    putPolicy("{\"leadDays\":[7,120,60]}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.leadDays[0]").value(120))
        .andExpect(jsonPath("$.leadDays[1]").value(60))
        .andExpect(jsonPath("$.leadDays[2]").value(7))
        .andExpect(jsonPath("$.custom").value(true));
    long far = contractEndingIn(ownerMembership, 130);
    long fourMonths = contractEndingIn(ownerMembership, 100);
    long twoMonths = contractEndingIn(ownerMembership, 40);

    noticeService.publishDue();

    assertThat(notices(far)).isZero();
    assertThat(notices(fourMonths)).isEqualTo(1);
    assertThat(
            text(
                "SELECT message FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
                    + " target_id = ?",
                fourMonths))
        .endsWith("100일 남았습니다");
    assertThat(notices(twoMonths)).isEqualTo(1);

    putPolicy("{\"leadDays\":null}", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.custom").value(false))
        .andExpect(jsonPath("$.leadDays[0]").value(90))
        .andExpect(jsonPath("$.defaultLeadDays.length()").value(3));
    long beyondDefault = contractEndingIn(ownerMembership, 100);
    noticeService.publishDue();
    assertThat(notices(beyondDefault)).isZero();
  }

  @Test
  void 기본_정책은_90_30_7일이고_중개사는_조회만_할_수_있다() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);

    mockMvc
        .perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(POLICY)
                .cookie(agentCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.custom").value(false))
        .andExpect(jsonPath("$.leadDays[0]").value(90))
        .andExpect(jsonPath("$.leadDays[2]").value(7));
    assertError(putPolicy("{\"leadDays\":[120]}", agentCookie), ErrorCode.FORBIDDEN);
  }

  @Test
  void 알림_기간의_잘못된_값은_필드_오류로_거절한다() throws Exception {
    assertFieldError(putPolicy("{}", ownerCookie), "leadDays", "REQUIRED");
    assertFieldError(putPolicy("{\"leadDays\":[]}", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(putPolicy("{\"leadDays\":[0]}", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(putPolicy("{\"leadDays\":[366]}", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(
        putPolicy("{\"leadDays\":[1,2,3,4,5,6,7]}", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(putPolicy("{\"leadDays\":[30,30]}", ownerCookie), "leadDays", "INVALID_VALUE");
    assertFieldError(putPolicy("{\"leadDays\":[\"a\"]}", ownerCookie), "leadDays", "INVALID_VALUE");
    assertFieldError(putPolicy("{\"leadDays\":[1.5]}", ownerCookie), "leadDays", "INVALID_VALUE");
    assertFieldError(putPolicy("{\"leadDays\":[30],\"x\":1}", ownerCookie), "x", "NOT_ALLOWED");
    assertThat(longValue("SELECT count(*) FROM office WHERE expiry_notice_lead_days IS NOT NULL"))
        .isZero();
  }

  @Test
  void 중개보조원이_되면_받은_계약_알림이_목록과_건수와_읽음_처리에서_함께_빠진다() throws Exception {
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long membership = agent.membership().getId();
    contractEndingIn(membership, 7);
    noticeService.publishDue();
    long notice = notificationItems(cookieOf(agent)).get(0).get("notificationId").longValue();
    assertThat(unread(agent)).isEqualTo(1);

    grantStepUp(ownerCookie);
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/memberships/" + membership + "/role",
                "{\"role\":\"DEPUTY\"}",
                ownerCookie,
                longValue("SELECT version FROM office_membership WHERE id = ?", membership)))
        .andExpect(status().isOk());

    long others =
        longValue(
            "SELECT count(*) FROM notification WHERE recipient_user_id = ? AND target_type IS"
                + " DISTINCT FROM 'CONTRACT'",
            agent.user().getId());
    assertThat(notificationItems(cookieOf(agent)))
        .hasSize((int) others)
        .noneMatch(item -> "CONTRACT".equals(item.get("targetType").asString()));
    assertThat(getJson("/api/notifications", cookieOf(agent)).get("totalElements").longValue())
        .isEqualTo(others);
    assertThat(unread(agent)).isEqualTo(others);
    assertError(
        mockMvc.perform(jsonPostAs("/api/notifications/" + notice + "/read", "", cookieOf(agent))),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(jsonPostAs("/api/notifications/read-all", "", cookieOf(agent)))
        .andExpect(status().isNoContent());
    assertThat(unread(agent)).isZero();
    assertThat(
            longValue("SELECT count(*) FROM notification WHERE read_at IS NULL AND id = ?", notice))
        .isEqualTo(1);

    jdbcTemplate.update("UPDATE office_membership SET role = 'AGENT' WHERE id = ?", membership);
    assertThat(unread(agent)).isEqualTo(1);
    mockMvc
        .perform(jsonPostAs("/api/notifications/" + notice + "/read", "", cookieOf(agent)))
        .andExpect(status().isNoContent());
    assertThat(unread(agent)).isZero();
  }

  private long unread(TestData.Staff staff) throws Exception {
    long count =
        getJson("/api/notifications?unreadOnly=true", cookieOf(staff))
            .get("totalElements")
            .longValue();
    assertThat(getJson("/api/home", cookieOf(staff)).get("unreadNotificationCount").longValue())
        .isEqualTo(count);
    return count;
  }

  @Test
  void 성공_기록을_남기지_못하면_알림도_남기지_않고_다음_실행이_한_번만_보낸다() throws Exception {
    long id = contractEndingIn(ownerMembership, 7);
    jdbcTemplate.execute(
        "CREATE FUNCTION reject_job_success() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF"
            + " NEW.status = 'SUCCESS' AND NEW.job_name = 'contract-expiry-notice' THEN RAISE"
            + " EXCEPTION 'rejected'; END IF; RETURN NEW; END $$");
    jdbcTemplate.execute(
        "CREATE TRIGGER reject_job_success BEFORE UPDATE ON system_job_run FOR EACH ROW EXECUTE"
            + " FUNCTION reject_job_success()");
    try {
      assertThat(noticeService.publishDue()).isZero();
    } finally {
      jdbcTemplate.execute("DROP TRIGGER reject_job_success ON system_job_run");
      jdbcTemplate.execute("DROP FUNCTION reject_job_success()");
    }
    assertThat(notices(id)).isZero();
    assertThat(
            text(
                "SELECT status FROM system_job_run WHERE idempotency_key = ?",
                "contract-expiry-notice:" + id + ":D7"))
        .isEqualTo("FAILED");

    assertThat(noticeService.publishDue()).isEqualTo(1);
    assertThat(noticeService.publishDue()).isZero();
    assertThat(notices(id)).isEqualTo(1);
  }
}
