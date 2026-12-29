package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class DeletionEffectIntegrationTest extends CustomerIntegrationTestBase {

  private ResultActions property(Cookie cookie, long id) throws Exception {
    return mockMvc.perform(authedGet("/api/deletion-effects/properties/" + id, cookie));
  }

  private ResultActions customer(Cookie cookie, long id) throws Exception {
    return mockMvc.perform(authedGet("/api/deletion-effects/customers/" + id, cookie));
  }

  private long rows(String table, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE id = ?", Long.class, id);
  }

  @Test
  void 연결이_없으면_영구_삭제라고_답하고_실제로_지워진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "임시", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "고객", null, owner.membership().getId());

    property(cookie, draft)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("DELETE"))
        .andExpect(jsonPath("$.restorable").value(false))
        .andExpect(jsonPath("$.links.length()").value(0));
    customer(cookie, person)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("DELETE"))
        .andExpect(jsonPath("$.restorable").value(false));

    mockMvc.perform(deleteAs("/api/properties/" + draft, cookie)).andExpect(status().isNoContent());
    mockMvc.perform(deleteAs("/api/customers/" + person, cookie)).andExpect(status().isNoContent());
    assertThat(rows("property", draft)).isZero();
    assertThat(rows("customer", person)).isZero();
    assertError(property(cookie, draft), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(customer(cookie, person), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 연결이_있으면_보관이라고_답하고_종류별_건수를_주며_복원까지_이어진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long draft = createProperty(cookie, "연결", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookie, "소유자", null, owner.membership().getId());
    linkOwnerOccupant(owner.office().getId(), draft, person, "OWNER", "2024-01-01");

    property(cookie, draft)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.restorable").value(true))
        .andExpect(jsonPath("$.links.length()").value(1))
        .andExpect(jsonPath("$.links[0].type").value("OWNER_OCCUPANT"))
        .andExpect(jsonPath("$.links[0].count").value(1))
        .andExpect(jsonPath("$.links[0].more").value(false));
    customer(cookie, person)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.links[0].type").value("OWNER_OCCUPANT"));

    mockMvc.perform(deleteAs("/api/properties/" + draft, cookie)).andExpect(status().isNoContent());
    mockMvc.perform(deleteAs("/api/customers/" + person, cookie)).andExpect(status().isNoContent());
    property(cookie, draft).andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"));
    customer(cookie, person)
        .andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"))
        .andExpect(jsonPath("$.restorable").value(true));

    mockMvc
        .perform(jsonPostAs("/api/customers/" + person + "/restore", "{}", cookie))
        .andExpect(status().isOk());
    customer(cookie, person).andExpect(jsonPath("$.effect").value("ARCHIVE"));
  }

  @Test
  void 체결된_계약이_있는_매물과_합쳐진_고객은_막는_이유를_답하고_실제로도_막힌다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long signed = createProperty(cookie, "계약", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, sale_price) VALUES (?, ?, 'SALE', ?, 'SIGNED', 'a', 'b',"
            + " '2026-01-01', '2026-02-01', 1)",
        owner.office().getId(),
        signed,
        owner.membership().getId());
    property(cookie, signed)
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.restorable").value(false))
        .andExpect(jsonPath("$.blockedBy[0].type").value("SIGNED_CONTRACT"));
    assertError(
        mockMvc.perform(deleteAs("/api/properties/" + signed, cookie)),
        ErrorCode.PROPERTY_HAS_ACTIVE_CONTRACT);

    long primary = createCustomer(cookie, "대표", null, owner.membership().getId());
    long merged = createCustomer(cookie, "병합", null, owner.membership().getId());
    mergeRow(primary, merged, owner.membership().getId());
    customer(cookie, merged)
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.blockedBy[0].type").value("MERGED_INTO_OTHER"));
    assertError(
        mockMvc.perform(deleteAs("/api/customers/" + merged, cookie)),
        ErrorCode.INVALID_TRANSITION);
    customer(cookie, primary)
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.links[0].type").value("MERGED_CUSTOMER"));
  }

  @Test
  void 다른_사무소_자료는_없는_것으로_답하고_중개보조원과_비로그인은_막는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long draft = createProperty(cookieOf(owner), "격리", categoryIdOf("OFFICETEL"));
    long person = createCustomer(cookieOf(owner), "격리", null, owner.membership().getId());

    assertError(property(cookieOf(other), draft), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(customer(cookieOf(other), person), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(property(cookieOf(deputy), draft), ErrorCode.FORBIDDEN);
    assertError(customer(cookieOf(deputy), person), ErrorCode.FORBIDDEN);
    assertError(property(null, draft), ErrorCode.UNAUTHENTICATED);
  }
}
