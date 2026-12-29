package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitRequestIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CobrokerageDisabledIntegrationTest extends VisitRequestIntegrationTestBase {

  @Test
  void 스위치가_꺼져_있으면_제안을_만들_수_없고_목록은_빈_상태다() throws Exception {
    RequestFixture f = requestFixture();
    String url =
        "/api/properties/"
            + f.propertyId()
            + "/access-approvals/"
            + f.approvalId()
            + "/cobrokerage-offers";

    assertError(
        mockMvc.perform(jsonPostAs(url, "{\"granteeOfficeId\":1,\"shareItems\":[]}", f.cookie())),
        ErrorCode.FEATURE_NOT_OPEN);
    for (String list : new String[] {url, "/api/cobrokerage-offers/received"}) {
      mockMvc
          .perform(authedGet(list, f.cookie()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.enabled").value(false))
          .andExpect(jsonPath("$.items").isEmpty())
          .andExpect(jsonPath("$.hasNext").value(false));
    }
  }

  private long existingOffer(RequestFixture f, TestData.Staff partner, String respondedAt) {
    Long grantId = null;
    if (respondedAt != null) {
      grantId =
          jdbcTemplate.queryForObject(
              "INSERT INTO visit_property_apply_grant (approval_id, property_id, owner_office_id,"
                  + " grantee_office_id, granted_by_membership_id, granted_at) VALUES (?, ?, ?,"
                  + " ?, ?, now()) RETURNING id",
              Long.class,
              f.approvalId(),
              f.propertyId(),
              f.owner().office().getId(),
              partner.office().getId(),
              f.owner().membership().getId());
    }
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_cobrokerage_offer (approval_id, property_id, owner_office_id,"
                + " grantee_office_id, offered_by_membership_id, share_price,"
                + " share_address_detail, offered_at, respond_by, status, responded_at,"
                + " responded_by_membership_id, grant_id) VALUES (?, ?, ?, ?, ?, true, true,"
                + " now() - interval '1 hour', now() + interval '1 day', ?, ?::timestamptz, ?, ?)"
                + " RETURNING id",
            Long.class,
            f.approvalId(),
            f.propertyId(),
            f.owner().office().getId(),
            partner.office().getId(),
            f.owner().membership().getId(),
            respondedAt == null ? "PENDING" : "ACCEPTED",
            respondedAt,
            respondedAt == null ? null : partner.membership().getId(),
            grantId);
    return id == null ? -1 : id;
  }

  @Test
  void 스위치를_끄면_이미_보낸_제안도_보이지_않고_수락할_수_없으며_거절은_할_수_있다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff partner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(partner);
    long offerId = existingOffer(f, partner, null);
    String ownerUrl =
        "/api/properties/"
            + f.propertyId()
            + "/access-approvals/"
            + f.approvalId()
            + "/cobrokerage-offers";

    mockMvc
        .perform(authedGet(ownerUrl, f.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc
        .perform(authedGet("/api/cobrokerage-offers/received", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.items").isEmpty());
    assertError(
        mockMvc.perform(jsonPostAs("/api/cobrokerage-offers/" + offerId + "/accept", "", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_property_apply_grant", Long.class))
        .isZero();
    mockMvc
        .perform(jsonPostAs("/api/cobrokerage-offers/" + offerId + "/decline", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("DECLINED"));
  }

  @Test
  void 스위치를_끄면_공유_매물은_막히고_이미_시작한_협업은_끝낼_수_있다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff partner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(partner);
    long offerId = existingOffer(f, partner, today() + "T00:00:00+09:00");

    assertError(
        mockMvc.perform(
            authedGet("/api/cobrokerage-offers/" + offerId + "/shared-property", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(jsonPostAs("/api/cobrokerage-offers/" + offerId + "/withdraw", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("ENDED"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_property_apply_grant WHERE revoked_at IS NOT NULL",
                Long.class))
        .isEqualTo(1);
  }
}
