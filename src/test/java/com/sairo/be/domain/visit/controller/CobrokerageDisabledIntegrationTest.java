package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CobrokerageDisabledIntegrationTest extends VisitOutcomeTestBase {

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
                  + " grantee_office_id, granted_by_membership_id, granted_at, offer_address_scope)"
                  + " VALUES (?, ?, ?, ?, ?, now(), 'SHARED') RETURNING id",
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

  @Test
  void 스위치를_끄면_제안으로_공유한_상세주소는_확정한_방문에서도_가리고_기존_허용은_그대로_보인다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff partner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(partner);
    long partnerOffice = partner.office().getId();
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address, applicant_registration_relation,"
            + " resulting_office_id, reviewed_at) VALUES (?, 'APPROVED', 'INDIVIDUAL', '서울', ?,"
            + " '1234567890', '사무소', '홍대표', '010-0000-0000', '서울', '대표', ?, now())",
        partner.user().getId(),
        "LIC-" + partnerOffice,
        partnerOffice);
    jdbcTemplate.update(
        "UPDATE property SET address_detail = '101동 1203호' WHERE id = ?", f.propertyId());
    long offerId = existingOffer(f, partner, today() + "T00:00:00+09:00");
    long id =
        createCoordination(
                cookie,
                insertCustomer(partnerOffice, partner.membership().getId(), "박수요"),
                null,
                today(),
                today().plusDays(10),
                f.propertyId())
            .get("coordinationId")
            .longValue();
    long candidateId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?", Long.class, id);
    submitCustomerSlots(cookie, id, visitDay(), 10, 16);
    setCoordinationStatus(id, "FINAL_CONFIRMATION_REQUIRED");
    long requestId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(id),
                            requestBody(candidateId, visitDay(), "10:00", "10:30"),
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();
    selectNow(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), requestId)
        .andExpect(status().isOk());

    mockMvc
        .perform(authedGet(coordinationUrl(id), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CONFIRMED"))
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());

    jdbcTemplate.update("DELETE FROM visit_cobrokerage_offer WHERE id = ?", offerId);
    mockMvc
        .perform(authedGet(coordinationUrl(id), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());

    jdbcTemplate.update("UPDATE visit_property_apply_grant SET offer_address_scope = NULL");
    mockMvc
        .perform(authedGet(coordinationUrl(id), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").value("101동 1203호"));
  }
}
