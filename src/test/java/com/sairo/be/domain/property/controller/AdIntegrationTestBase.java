package com.sairo.be.domain.property.controller;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.property.ads-enabled=true")
public abstract class AdIntegrationTestBase extends PropertyIntegrationTestBase {

  protected static final String PHONE = "02-555-0100";
  protected static final String OWNER_NAME = "가나다라";
  protected static final String OWNER_PHONE = "010-1234-5678";
  protected static final String MEMO = "최저 구천만원까지 조정 가능";
  protected static final String DETAIL = "101동 1203호";

  protected TestData.Staff owner;
  protected TestData.Staff agent;
  protected Cookie ownerCookie;
  protected Cookie agentCookie;
  protected long officeId;
  protected long property;
  protected long channel;

  @BeforeEach
  void setUpAds() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    ownerCookie = cookieOf(owner);
    agentCookie = cookieOf(agent);
    officeId = owner.office().getId();
    property = listedProperty("시험 매물", "서울특별시 시험구 시험동 100-1");
    long person = insertCustomer(officeId, agent.membership().getId(), OWNER_NAME);
    jdbcTemplate.update("UPDATE customer SET phone = ? WHERE id = ?", OWNER_PHONE, person);
    linkOwnerOccupant(officeId, property, person, "OWNER", "2020-01-01");
    ok(
        jsonPutAs(
            "/api/ad-channels/contact",
            "{\"registeredPhone\":\"" + PHONE + "\"}",
            ownerCookie,
            null));
    channel = newChannel("채널 가", "FIELDS");
  }

  protected long listedProperty(String name, String address) throws Exception {
    long id = createProperty(ownerCookie, name, categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET address = ?, address_detail = ?, memo = ?, exclusive_area_sqm ="
            + " 59.97, maintenance_fee_amount = 100000, registration_stage = 'ACTIVE',"
            + " managing_membership_id = ? WHERE id = ?",
        address,
        DETAIL,
        MEMO,
        agent.membership().getId(),
        id);
    insertOffer(id, "MONTHLY", "AVAILABLE", null, 10_000_000L, 800_000L);
    return id;
  }

  protected long newChannel(String name, String format) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/ad-channels",
                        "{\"name\":\"" + name + "\",\"format\":\"" + format + "\"}",
                        ownerCookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("channelId")
        .longValue();
  }

  protected static String profile(String headline, String body) {
    return """
    {"kind":"MULTI_HOUSE","headline":"%s","body":"%s",
     "location":"서울특별시 시험구 시험동 100-1","usage":"공동주택","floor":3,"totalFloors":15,
     "approvalKind":"USE_APPROVAL","approvalDate":"2015-04-01","direction":"SOUTH",
     "directionBasis":"LIVING_ROOM","rooms":2,"bathrooms":1,"immediateMoveIn":true,
     "parkingTotal":120,"maintenanceType":"FIXED",
     "maintenanceItems":{"COMMON":70000,"WATER":30000}}
    """
        .formatted(headline, body);
  }

  protected void saveProfile(long propertyId) throws Exception {
    ok(
        jsonPutAs(
            "/api/properties/" + propertyId + "/ad-profile",
            profile("역세권 투룸", "채광이 좋습니다."),
            agentCookie,
            null));
  }

  protected JsonNode preview(long propertyId, long channelId) throws Exception {
    return ok(
        authedGet(
            "/api/properties/" + propertyId + "/ad-preview?dealType=MONTHLY&channelId=" + channelId,
            agentCookie));
  }

  protected String confirmBody(long propertyId, long channelId) throws Exception {
    return "{\"propertyId\":"
        + propertyId
        + ",\"channelId\":"
        + channelId
        + ",\"dealType\":\"MONTHLY\",\"previewToken\":\""
        + preview(propertyId, channelId).get("previewToken").asString()
        + "\",\"acknowledged\":[\"BUILDING_DONG\"]}";
  }

  protected long confirmed(long propertyId, long channelId) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs("/api/ad-postings", confirmBody(propertyId, channelId), agentCookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("postingId")
        .longValue();
  }

  protected JsonNode act(long posting, String action, String body, Cookie cookie) throws Exception {
    return ok(request(posting, action, body, cookie));
  }

  protected org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(
      long posting, String action, String body, Cookie cookie) {
    return jsonPostAs("/api/ad-postings/" + posting + "/" + action, body, cookie)
        .header("If-Match", version(posting));
  }

  protected long version(long posting) {
    return jdbcTemplate.queryForObject(
        "SELECT version FROM ad_posting WHERE id = ?", Long.class, posting);
  }

  protected long posted(long propertyId, long channelId) throws Exception {
    long posting = confirmed(propertyId, channelId);
    act(posting, "export", "", agentCookie);
    act(posting, "posted", "{\"externalUrl\":\"https://example.com/1\"}", agentCookie);
    return posting;
  }

  protected String reconfirmBody(long posting) throws Exception {
    return "{\"previewToken\":\""
        + ok(authedGet("/api/ad-postings/" + posting, agentCookie)).get("previewToken").asString()
        + "\",\"acknowledged\":[\"BUILDING_DONG\"]}";
  }

  protected void changeRent(long rent) throws Exception {
    long offer =
        jdbcTemplate.queryForObject(
            "SELECT id FROM property_offer WHERE property_id = ? ORDER BY id DESC LIMIT 1",
            Long.class,
            property);
    ok(
        jsonPatchAs(
            "/api/properties/" + property + "/offers/" + offer,
            "{\"monthlyRentAmount\":" + rent + "}",
            agentCookie,
            propertyVersion(property)));
  }

  protected String statusOf(long posting) {
    return jdbcTemplate.queryForObject(
        "SELECT state || ' ' || attention || ' ' || attention_reasons FROM ad_posting WHERE id = ?",
        String.class,
        posting);
  }

  protected List<String> tasks() {
    return jdbcTemplate.queryForList(
        "SELECT status || ' ' || source_type || ' ' || assignee_membership_id || ' ' || title FROM"
            + " task WHERE office_id = ? ORDER BY id",
        String.class,
        officeId);
  }

  protected JsonNode ok(org.springframework.test.web.servlet.RequestBuilder request)
      throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }
}
