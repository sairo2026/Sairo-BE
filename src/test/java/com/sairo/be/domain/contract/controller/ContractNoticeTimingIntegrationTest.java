package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractExpiryNoticeService;
import com.sairo.be.domain.contract.service.ContractScheduleNoticeService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.sql.Date;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.contract.notice-timing-enabled=true",
      "sairo.contract.followup-extended-enabled=true"
    })
class ContractNoticeTimingIntegrationTest extends ContractIntegrationTestBase {

  private static final String BASE = "/api/offices/current/contract-notice-timings";
  private static final String LEGACY = "/api/offices/current/expiry-notice-policy";

  @Autowired private ContractExpiryNoticeService expiryNotices;
  @Autowired private ContractScheduleNoticeService scheduleNotices;

  private int sequence;

  private ResultActions set(String kind, String leadDays, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPutAs(BASE + "/" + kind, "{\"leadDays\":" + leadDays + "}", cookie, null));
  }

  private void changed(String kind, String leadDays) throws Exception {
    set(kind, leadDays, ownerCookie).andExpect(status().isOk());
  }

  private long contract(LocalDate start, LocalDate end) throws Exception {
    sequence++;
    return createJeonse(
        addressedProperty(ownerCookie, "일정 매물" + sequence, "서울시 마포구 합정동 " + (200 + sequence)),
        start,
        end);
  }

  private long endingIn(long days) throws Exception {
    return contract(today().minusDays(5), today().plusDays(days));
  }

  private void interim(long contractId, LocalDate date) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/contracts/" + contractId + "/payment-schedules",
                "{\"installmentType\":\"INTERIM\",\"sequenceNo\":1,\"scheduledDate\":\""
                    + date
                    + "\",\"scheduledAmount\":50000000}",
                ownerCookie))
        .andExpect(status().isCreated());
  }

  private long expiry(long contractId) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_EXPIRY' AND"
            + " target_id = ?",
        contractId);
  }

  private long scheduled(long contractId, String phrase) {
    return longValue(
        "SELECT count(*) FROM notification WHERE notification_type = 'CONTRACT_SCHEDULE_DUE' AND"
            + " target_id = ? AND message LIKE ?",
        contractId,
        "%" + phrase + "%");
  }

  @Test
  void 기본값은_지금_동작과_같고_법정_기한은_편의_알림과_따로_비워_보여_준다() throws Exception {
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    mockMvc
        .perform(authedGet(BASE, agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(
            jsonPath("$.items[*].kind")
                .value(contains("LEASE_EXPIRY", "INTERIM", "BALANCE", "MOVE_IN")))
        .andExpect(jsonPath("$.items[0].category").value("CONVENIENCE"))
        .andExpect(jsonPath("$.items[0].leadDays").value(contains(90, 30, 7)))
        .andExpect(jsonPath("$.items[0].custom").value(false))
        .andExpect(jsonPath("$.items[0].active").value(true))
        .andExpect(jsonPath("$.items[1].leadDays").value(contains(7, 1)))
        .andExpect(jsonPath("$.items[1].defaultLeadDays").value(contains(7, 1)))
        .andExpect(jsonPath("$.items[1].changedAt").value(nullValue()))
        .andExpect(jsonPath("$.statutoryDeadlines.length()").value(1))
        .andExpect(jsonPath("$.statutoryDeadlines[0].kind").value("LEASE_RENEWAL_NOTICE"))
        .andExpect(jsonPath("$.statutoryDeadlines[0].category").value("STATUTORY"))
        .andExpect(jsonPath("$.statutoryDeadlines[0].configurable").value(false))
        .andExpect(jsonPath("$.statutoryDeadlines[0].basisDefined").value(false))
        .andExpect(jsonPath("$.statutoryDeadlines[0].leadDays").value(nullValue()));

    long near = endingIn(20);
    long far = endingIn(91);
    long moving = contract(today().plusDays(7), today().plusYears(2));
    long later = contract(today().plusDays(8), today().plusYears(2));
    expiryNotices.publishDue();
    scheduleNotices.publishDue();
    assertThat(expiry(near)).isEqualTo(1);
    assertThat(expiry(far)).isZero();
    assertThat(scheduled(moving, "입주 예정일이 7일")).isEqualTo(1);
    assertThat(scheduled(moving, "잔금 예정일이 7일")).isEqualTo(1);
    assertThat(scheduled(later, "")).isZero();
  }

  @Test
  void 만기_시점을_바꾸면_지나간_단계는_보내지_않고_다음_단계부터_한_번_보낸다() throws Exception {
    long id = endingIn(40);
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);

    changed("LEASE_EXPIRY", "[60,30,7]");
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE contract SET lease_end_date = ? WHERE id = ?",
        Date.valueOf(today().plusDays(30)),
        id);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(2);

    long created = endingIn(40);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(created)).isEqualTo(1);
  }

  @Test
  void 바꾼_뒤에_정정한_계약은_새_날짜의_현재_단계를_한_번_받는다() throws Exception {
    long id = endingIn(40);
    changed("LEASE_EXPIRY", "[60]");
    expiryNotices.publishDue();
    assertThat(expiry(id)).isZero();

    jdbcTemplate.update(
        "UPDATE contract_revision SET recorded_at = now() + interval '1 second' WHERE contract_id"
            + " = ?",
        id);
    expiryNotices.publishDue();
    expiryNotices.publishDue();
    assertThat(expiry(id)).isEqualTo(1);
  }

  @Test
  void 중도금_잔금_입주는_종류마다_따로_끄고_옮긴다() throws Exception {
    long before = contract(today().plusDays(10), today().plusYears(2));
    interim(before, today().plusDays(5));
    changed("BALANCE", "[3,14]");
    changed("INTERIM", "[]");
    mockMvc
        .perform(authedGet(BASE, ownerCookie))
        .andExpect(jsonPath("$.items[1].leadDays.length()").value(0))
        .andExpect(jsonPath("$.items[1].active").value(false))
        .andExpect(jsonPath("$.items[1].custom").value(true))
        .andExpect(jsonPath("$.items[2].leadDays").value(contains(14, 3)))
        .andExpect(jsonPath("$.items[3].custom").value(false));

    assertThat(scheduleNotices.publishDue()).isZero();

    long after = contract(today().plusDays(10), today().plusYears(2));
    interim(after, today().plusDays(5));
    assertThat(scheduleNotices.publishDue()).isEqualTo(1);
    assertThat(scheduleNotices.publishDue()).isZero();
    assertThat(scheduled(after, "잔금 예정일이 10일")).isEqualTo(1);
    assertThat(scheduled(before, "")).isZero();
  }

  @Test
  void 설정을_되돌렸다가_다시_바꿔도_같은_단계는_한_번만_간다() throws Exception {
    long id = contract(today().plusDays(10), today().plusYears(2));
    changed("MOVE_IN", "[10]");
    assertThat(scheduleNotices.publishDue()).isEqualTo(1);
    changed("MOVE_IN", "null");
    assertThat(scheduleNotices.publishDue()).isZero();
    changed("MOVE_IN", "[10]");
    assertThat(scheduleNotices.publishDue()).isZero();
    assertThat(scheduled(id, "입주 예정일")).isEqualTo(1);
  }

  @Test
  void 만기_설정은_기존_주소와_같은_값이고_같은_값을_다시_보내면_변경_시각이_그대로다() throws Exception {
    long id = endingIn(40);
    mockMvc
        .perform(jsonPutAs(LEGACY, "{\"leadDays\":[50]}", ownerCookie, null))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet(BASE, ownerCookie))
        .andExpect(jsonPath("$.items[0].leadDays").value(contains(50)))
        .andExpect(jsonPath("$.items[0].custom").value(true));
    expiryNotices.publishDue();
    assertThat(expiry(id)).isZero();

    String changedAt = changedAt("LEASE_EXPIRY");
    changed("LEASE_EXPIRY", "[50]");
    assertThat(changedAt("LEASE_EXPIRY")).isEqualTo(changedAt);
    changed("LEASE_EXPIRY", "[45]");
    mockMvc
        .perform(authedGet(LEGACY, ownerCookie))
        .andExpect(jsonPath("$.leadDays").value(contains(45)));
    changed("LEASE_EXPIRY", "null");
    mockMvc.perform(authedGet(LEGACY, ownerCookie)).andExpect(jsonPath("$.custom").value(false));
  }

  private String changedAt(String kind) {
    return text(
        "SELECT changed_at::text FROM contract_notice_timing WHERE office_id = ? AND notice_kind ="
            + " ?",
        officeId,
        kind);
  }

  @Test
  void 법정_기한과_잘못된_값과_권한_없는_변경은_거절하고_다른_사무소에는_영향이_없다() throws Exception {
    assertFieldError(set("LEASE_RENEWAL_NOTICE", "[30]", ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(set("LEASE_RENEWAL_NOTICE", "[]", ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(set("UNKNOWN", "[30]", ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(set("LEASE_EXPIRY", "[]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("LEASE_EXPIRY", "[366]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[91]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[0]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[1,2,3,4,5,6,7]", ownerCookie), "leadDays", "OUT_OF_RANGE");
    assertFieldError(set("BALANCE", "[7,7]", ownerCookie), "leadDays", "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(jsonPutAs(BASE + "/BALANCE", "{}", ownerCookie, null)),
        "leadDays",
        "REQUIRED");
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    assertError(set("BALANCE", "[5]", agent), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(BASE, deputy)), ErrorCode.FORBIDDEN);
    assertThat(longValue("SELECT count(*) FROM contract_notice_timing")).isZero();

    changed("BALANCE", "[5]");
    mockMvc
        .perform(authedGet(BASE, cookieOf(newStaff(OfficeMembershipRole.OWNER))))
        .andExpect(jsonPath("$.items[2].custom").value(false));
  }
}
