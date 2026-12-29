package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class VisitContactRecordIntegrationTest extends VisitIntegrationTestBase {

  private record Fixture(Cookie cookie, long coordinationId, long property) {}

  private Fixture fixture() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "이수요");
    long property = newProperty(cookie);
    JsonNode created =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/visit-coordinations",
                        createBody(customer, null, today(), today().plusDays(5), List.of(property)),
                        cookie))
                .andExpect(status().isCreated())
                .andReturn());
    return new Fixture(cookie, created.get("coordinationId").longValue(), property);
  }

  private static String url(long coordinationId) {
    return "/api/visit-coordinations/" + coordinationId + "/contact-records";
  }

  private static String startsAt(long hours) {
    return Instant.now().plus(hours, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private static String body(String kind, boolean outside, String extra) {
    return "{\"recordKind\":\""
        + kind
        + "\",\"contactParty\":\"BOTH\",\"contactMethod\":\"PHONE\",\"visitStartsAt\":\""
        + startsAt(3)
        + "\",\"outsideApprovedTime\":"
        + outside
        + extra
        + "}";
  }

  private long count(long coordinationId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM visit_contact_record WHERE coordination_id = ?",
        Long.class,
        coordinationId);
  }

  @Test
  void 예약_없는_현장_방문을_기록하면_저장되고_일정은_바뀌지_않는다() throws Exception {
    Fixture f = fixture();
    long version =
        jdbcTemplate.queryForObject(
            "SELECT version FROM visit_coordination WHERE id = ?", Long.class, f.coordinationId());

    mockMvc
        .perform(
            jsonPostAs(
                url(f.coordinationId()),
                body("WALK_IN", false, ",\"propertyId\":" + f.property() + ",\"memo\":\"현장 방문\""),
                f.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.recordKind").value("WALK_IN"))
        .andExpect(jsonPath("$.outsideApprovedTime").value(false))
        .andExpect(jsonPath("$.propertyId").value(f.property()))
        .andExpect(jsonPath("$.memo").value("현장 방문"))
        .andExpect(jsonPath("$.recordedByName").isNotEmpty())
        .andExpect(jsonPath("$.recordedByMembershipId").value(nullValue()));

    assertThat(count(f.coordinationId())).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT version FROM visit_coordination WHERE id = ?",
                Long.class,
                f.coordinationId()))
        .isEqualTo(version);
  }

  @Test
  void 승인_시간_밖_방문은_승인자_동의가_없으면_기록할_수_없고_있으면_기록한다() throws Exception {
    Fixture f = fixture();

    assertFieldError(
        mockMvc.perform(
            jsonPostAs(url(f.coordinationId()), body("EMERGENCY", true, ""), f.cookie())),
        "approverConsentMethod",
        "REQUIRED");
    assertThat(count(f.coordinationId())).isZero();

    String consent =
        ",\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\""
            + Instant.now().minus(5, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)
            + "\"";
    mockMvc
        .perform(jsonPostAs(url(f.coordinationId()), body("EMERGENCY", true, consent), f.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.outsideApprovedTime").value(true))
        .andExpect(jsonPath("$.approverConsentMethod").value("PHONE"));
    assertThat(count(f.coordinationId())).isEqualTo(1);
  }

  @Test
  void 동의_방법과_시각은_함께_입력해야_하고_미래_시각은_거절한다() throws Exception {
    Fixture f = fixture();

    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                url(f.coordinationId()),
                body("PHONE_AGREED", false, ",\"approverConsentMethod\":\"PHONE\""),
                f.cookie())),
        "approverConsentedAt",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                url(f.coordinationId()),
                body(
                    "PHONE_AGREED",
                    true,
                    ",\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\""
                        + startsAt(2)
                        + "\""),
                f.cookie())),
        "approverConsentedAt",
        "OUT_OF_RANGE");
    assertThat(count(f.coordinationId())).isZero();
  }

  @Test
  void 메모에_전화번호가_있으면_거절한다() throws Exception {
    Fixture f = fixture();

    for (String memo : new String[] {"010-1234-5678로 연락", "연락처 01012345678", "02 123 4567"}) {
      assertFieldError(
          mockMvc.perform(
              jsonPostAs(
                  url(f.coordinationId()),
                  body("PHONE_AGREED", false, ",\"memo\":\"" + memo + "\""),
                  f.cookie())),
          "memo",
          "INVALID_VALUE");
    }
    mockMvc
        .perform(
            jsonPostAs(
                url(f.coordinationId()),
                body("PHONE_AGREED", false, ",\"memo\":\"5시에 보기로 함\""),
                f.cookie()))
        .andExpect(status().isCreated());
  }

  @Test
  void 후보가_아닌_매물과_범위_밖_방문_시각과_알_수_없는_값을_거절한다() throws Exception {
    Fixture f = fixture();
    long other = newProperty(f.cookie());

    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                url(f.coordinationId()),
                body("WALK_IN", false, ",\"propertyId\":" + other),
                f.cookie())),
        "propertyId",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                url(f.coordinationId()),
                "{\"recordKind\":\"WALK_IN\",\"contactParty\":\"BOTH\",\"contactMethod\":\"PHONE\","
                    + "\"visitStartsAt\":\""
                    + startsAt(24 * 60)
                    + "\",\"outsideApprovedTime\":false}",
                f.cookie())),
        "visitStartsAt",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(url(f.coordinationId()), body("DROP_IN", false, ""), f.cookie())),
        "recordKind",
        "NOT_ALLOWED");
    assertThat(count(f.coordinationId())).isZero();
  }

  @Test
  void 취소된_조율과_다른_사무소의_조율에는_기록할_수_없다() throws Exception {
    Fixture f = fixture();
    var foreign = newStaff(OfficeMembershipRole.OWNER);

    assertError(
        mockMvc.perform(
            jsonPostAs(url(f.coordinationId()), body("WALK_IN", false, ""), cookieOf(foreign))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            MockMvcRequestBuilders.get(url(f.coordinationId())).cookie(cookieOf(foreign))),
        ErrorCode.RESOURCE_NOT_FOUND);

    jdbcTemplate.update(
        "UPDATE visit_coordination SET status = 'CANCELLED', cancelled_at = now() WHERE id = ?",
        f.coordinationId());
    assertError(
        mockMvc.perform(
            jsonPostAs(url(f.coordinationId()), body("WALK_IN", false, ""), f.cookie())),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 목록은_최신순이다() throws Exception {
    Fixture f = fixture();
    for (String kind : new String[] {"EMERGENCY", "WALK_IN", "PHONE_AGREED"}) {
      mockMvc
          .perform(jsonPostAs(url(f.coordinationId()), body(kind, false, ""), f.cookie()))
          .andExpect(status().isCreated());
    }

    mockMvc
        .perform(MockMvcRequestBuilders.get(url(f.coordinationId())).cookie(f.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(3))
        .andExpect(jsonPath("$.items[0].recordKind").value("PHONE_AGREED"))
        .andExpect(jsonPath("$.items[2].recordKind").value("EMERGENCY"));
  }

  @Test
  void 중개보조원은_승인자_동의를_스스로_기록할_수_없고_시간_안_방문은_기록한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    addAgentToRoster(owner.office().getId());
    Cookie ownerCookie = cookieOf(owner);
    Cookie deputyCookie = cookieOf(deputy);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "이수요");
    long id =
        createCoordination(
                ownerCookie,
                customer,
                deputy.membership().getId(),
                today(),
                today().plusDays(5),
                newProperty(ownerCookie))
            .get("coordinationId")
            .longValue();
    String consent =
        ",\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\""
            + Instant.now().minus(5, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)
            + "\"";

    assertError(
        mockMvc.perform(jsonPostAs(url(id), body("EMERGENCY", true, consent), deputyCookie)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs(url(id), body("WALK_IN", false, consent), deputyCookie)),
        ErrorCode.FORBIDDEN);
    assertThat(count(id)).isZero();

    mockMvc
        .perform(jsonPostAs(url(id), body("WALK_IN", false, ""), deputyCookie))
        .andExpect(status().isCreated());
    assertThat(count(id)).isEqualTo(1);
  }
}
