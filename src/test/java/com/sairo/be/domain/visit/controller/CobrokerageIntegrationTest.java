package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.OfficeDataPurger;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.ApprovalAccess;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockProbe;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.visit.cobrokerage-acceptance-enabled=true")
class CobrokerageIntegrationTest extends VisitOutcomeTestBase {

  private static final String RECEIVED = "/api/cobrokerage-offers";

  @Autowired private OfficeDataPurger purger;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AdvisoryLock advisoryLock;

  @BeforeEach
  void resetRateLimits() {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
  }

  private record Partner(TestData.Staff staff, Cookie cookie) {

    long officeId() {
      return staff.office().getId();
    }

    long membershipId() {
      return staff.membership().getId();
    }
  }

  private Partner partner() {
    TestData.Staff staff = newStaff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address, applicant_registration_relation,"
            + " resulting_office_id, reviewed_at) VALUES (?, 'APPROVED', 'INDIVIDUAL', '서울', ?,"
            + " '1234567890', '사무소', '홍대표', '010-0000-0000', '서울', '대표', ?, now())",
        staff.user().getId(),
        "LIC-" + System.nanoTime(),
        staff.office().getId());
    return new Partner(staff, cookieOf(staff));
  }

  private RequestFixture owner() throws Exception {
    RequestFixture f = requestFixture();
    jdbcTemplate.update(
        "UPDATE property SET address = '서울 강남구 시험로 77', address_detail = '101동 1203호' WHERE id = ?",
        f.propertyId());
    jdbcTemplate.update("DELETE FROM property_offer WHERE property_id = ?", f.propertyId());
    insertOffer(f.propertyId(), "SALE", "AVAILABLE", 900_000_000L, null, null);
    return f;
  }

  private static String approvalUrl(RequestFixture f) {
    return "/api/properties/" + f.propertyId() + "/access-approvals/" + f.approvalId();
  }

  private static String offersUrl(RequestFixture f) {
    return approvalUrl(f) + "/cobrokerage-offers";
  }

  private static String body(Partner partner, String shareItems) {
    return "{\"granteeOfficeId\":" + partner.officeId() + ",\"shareItems\":[" + shareItems + "]}";
  }

  private long offer(RequestFixture f, String body) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(offersUrl(f), body, f.cookie()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.grantId").doesNotExist())
                .andReturn())
        .get("offerId")
        .longValue();
  }

  private ResultActions respond(long offerId, String action, Cookie cookie) throws Exception {
    return mockMvc.perform(jsonPostAs(RECEIVED + "/" + offerId + "/" + action, "", cookie));
  }

  private long accept(long offerId, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            respond(offerId, "accept", cookie)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("ACCEPTED"))
                .andReturn())
        .get("grantId")
        .longValue();
  }

  private ResultActions get(String url, Cookie cookie) throws Exception {
    return mockMvc.perform(authedGet(url, cookie));
  }

  private long receivedGrants(Partner partner) throws Exception {
    return AuthFlowSupport.json(
            get("/api/apply-grants/received", partner.cookie())
                .andExpect(status().isOk())
                .andReturn())
        .get("totalElements")
        .longValue();
  }

  @Test
  void 수락하기_전에는_지역까지만_보이고_신청_허용이_없다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, "\"PRICE\""));

    String received =
        get(RECEIVED + "/received?state=PENDING", partner.cookie())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].offerId").value(offerId))
            .andExpect(jsonPath("$.items[0].region").value("서울 강남구"))
            .andExpect(jsonPath("$.items[0].dealTypes", contains("SALE")))
            .andExpect(jsonPath("$.items[0].shareItems", contains("PRICE")))
            .andExpect(jsonPath("$.items[0].canRespond").value(true))
            .andExpect(jsonPath("$.items[0].propertyId").doesNotExist())
            .andExpect(jsonPath("$.items[0].grantId").doesNotExist())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(received).doesNotContain("시험로", "1203호", "900000000", "이수요");
    assertThat(receivedGrants(partner)).isZero();
    assertThat(count("SELECT count(*) FROM visit_property_apply_grant")).isZero();
    assertError(
        get(RECEIVED + "/" + offerId + "/shared-property", partner.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            count(
                "SELECT count(*) FROM notification WHERE notification_type = 'COBROKERAGE' AND"
                    + " recipient_user_id = ?",
                partner.staff().user().getId()))
        .isEqualTo(1);
  }

  @Test
  void 수락하면_신청_허용이_생기고_고른_항목만_공유한다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, "\"PRICE\""));

    long grantId = accept(offerId, partner.cookie());

    assertThat(accept(offerId, partner.cookie())).isEqualTo(grantId);
    assertThat(receivedGrants(partner)).isEqualTo(1);
    String shared =
        get(RECEIVED + "/" + offerId + "/shared-property", partner.cookie())
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.propertyId").value(f.propertyId()))
            .andExpect(jsonPath("$.propertyAddress").value("서울 강남구 시험로 77"))
            .andExpect(jsonPath("$.addressDetail").doesNotExist())
            .andExpect(jsonPath("$.deals[0].dealType").value("SALE"))
            .andExpect(jsonPath("$.deals[0].salePrice").value(900_000_000L))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(shared).doesNotContain("이수요", "1203호", "customer");
    get(offersUrl(f), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].state").value("ACCEPTED"))
        .andExpect(jsonPath("$.items[0].grantId").value(grantId));
    createCoordination(
        partner.cookie(),
        insertCustomer(partner.officeId(), partner.membershipId(), "박수요"),
        null,
        today(),
        today().plusDays(10),
        f.propertyId());
  }

  @Test
  void 상세주소만_고르면_금액은_비운다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, "\"ADDRESS_DETAIL\""));
    accept(offerId, partner.cookie());

    get(RECEIVED + "/" + offerId + "/shared-property", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.addressDetail").value("101동 1203호"))
        .andExpect(jsonPath("$.deals[0].dealType").value("SALE"))
        .andExpect(jsonPath("$.deals[0].salePrice").doesNotExist());
  }

  @Test
  void 거절과_취소는_허용을_만들지_않고_다시_제안할_수_있다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long declined = offer(f, body(partner, ""));
    assertError(
        mockMvc.perform(jsonPostAs(offersUrl(f), body(partner, ""), f.cookie())),
        ErrorCode.APPLY_GRANT_DUPLICATE_ACTIVE);
    for (int i = 0; i < 2; i++) {
      respond(declined, "decline", partner.cookie())
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.state").value("DECLINED"));
    }
    assertError(respond(declined, "accept", partner.cookie()), ErrorCode.INVALID_TRANSITION);

    long cancelled = offer(f, body(partner, ""));
    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(jsonPostAs(offersUrl(f) + "/" + cancelled + "/cancel", "", f.cookie()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.state").value("CANCELLED"));
    }
    assertError(respond(cancelled, "accept", partner.cookie()), ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(jsonPostAs(offersUrl(f) + "/" + declined + "/cancel", "", f.cookie())),
        ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM visit_property_apply_grant")).isZero();
  }

  @Test
  void 받은_쪽이_끝내면_허용이_회수되고_이력에_상대_이름을_주지_않는다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, "\"PRICE\""));
    assertError(respond(offerId, "withdraw", partner.cookie()), ErrorCode.INVALID_TRANSITION);
    long grantId = accept(offerId, partner.cookie());

    for (int i = 0; i < 2; i++) {
      respond(offerId, "withdraw", partner.cookie())
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.state").value("ENDED"))
          .andExpect(jsonPath("$.propertyId").doesNotExist());
    }

    assertThat(receivedGrants(partner)).isZero();
    assertError(
        get(RECEIVED + "/" + offerId + "/shared-property", partner.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(
            count(
                "SELECT count(*) FROM visit_property_apply_grant_event WHERE grant_id = ? AND"
                    + " event_type = 'REVOKED' AND reason = 'GRANTEE_WITHDRAWN'",
                grantId))
        .isEqualTo(1);
    JsonNode events =
        AuthFlowSupport.json(
                get(offersUrl(f) + "/" + offerId + "/events", f.cookie())
                    .andExpect(status().isOk())
                    .andExpect(
                        jsonPath(
                            "$.items[*].eventType", contains("OFFERED", "ACCEPTED", "WITHDRAWN")))
                    .andReturn())
            .get("items");
    assertThat(events.get(0).get("actorName").asString()).isEqualTo(f.owner().user().getName());
    assertThat(events.get(1).hasNonNull("actorName")).isFalse();
  }

  @Test
  void 소유_사무소가_회수하면_협업이_끝난다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, "\"PRICE\""));
    long grantId = accept(offerId, partner.cookie());

    mockMvc
        .perform(
            jsonPostAs(
                approvalUrl(f) + "/apply-grants/" + grantId + "/revoke",
                "{\"reason\":\"협업 종료\"}",
                f.cookie()))
        .andExpect(status().isOk());

    get(RECEIVED + "/received", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].state").value("ENDED"));
    assertError(
        get(RECEIVED + "/" + offerId + "/shared-property", partner.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 기한이_지난_제안은_답할_수_없고_새로_제안하면_만료_이력이_남는다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long expired = offer(f, body(partner, ""));
    jdbcTemplate.update(
        "UPDATE visit_cobrokerage_offer SET offered_at = now() - interval '15 days', respond_by ="
            + " now() - interval '1 day' WHERE id = ?",
        expired);

    assertError(respond(expired, "accept", partner.cookie()), ErrorCode.INVALID_TRANSITION);
    get(RECEIVED + "/received?state=EXPIRED", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].offerId").value(expired));
    offer(f, body(partner, ""));
    get(offersUrl(f) + "/" + expired + "/events", f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[*].eventType", contains("OFFERED", "EXPIRED")));
  }

  @Test
  void 끝내기는_승인을_기다리는_동안_제안과_허용과_조율을_잡지_않는다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, ""));
    long grantId = accept(offerId, partner.cookie());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    probe
        .waiting(
            () -> advisoryLock.lockForTransaction(ApprovalAccess.lockKey(f.approvalId())),
            () -> respond(offerId, "withdraw", partner.cookie()),
            () -> {
              probe.requireFree("visit_cobrokerage_offer", offerId);
              probe.requireFree("visit_property_apply_grant", grantId);
              probe.requireFree("visit_coordination", f.coordinationId());
            })
        .andExpect(status().isOk());
  }

  @Test
  void 답을_기다리는_제안이_있는_매물의_보관은_승인을_기다리는_동안_매물을_잡지_않는다() throws Exception {
    RequestFixture f = owner();
    long offerId = offer(f, body(partner(), ""));
    cancel(f.cookie(), f.coordinationId(), "{\"reason\":\"매물 거래 종료\"}").andExpect(status().isOk());
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    probe
        .waiting(
            () -> advisoryLock.lockForTransaction(ApprovalAccess.lockKey(f.approvalId())),
            () -> mockMvc.perform(deleteAs("/api/properties/" + f.propertyId(), f.cookie())),
            () -> {
              probe.requireFree("property", f.propertyId());
              probe.requireFree("visit_cobrokerage_offer", offerId);
            })
        .andExpect(status().isNoContent());
  }

  @Test
  void 매물을_보관하면_답을_기다리던_제안은_지난_것이_된다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, ""));
    cancel(f.cookie(), f.coordinationId(), "{\"reason\":\"매물 거래 종료\"}").andExpect(status().isOk());
    mockMvc
        .perform(deleteAs("/api/properties/" + f.propertyId(), f.cookie()))
        .andExpect(status().isNoContent());

    get(RECEIVED + "/received", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].state").value("EXPIRED"));
    assertError(respond(offerId, "accept", partner.cookie()), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 다른_사무소와_권한_없는_구성원은_답하거나_볼_수_없다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    Partner stranger = partner();
    TestData.Staff agentStaff = staffIn(partner.staff().office(), OfficeMembershipRole.AGENT);
    Cookie agent = cookieOf(agentStaff);
    Cookie deputy = cookieOf(staffIn(partner.staff().office(), OfficeMembershipRole.DEPUTY));
    long officeOffer = offer(f, body(partner, "\"PRICE\""));

    assertError(respond(officeOffer, "accept", stranger.cookie()), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(respond(officeOffer, "accept", f.cookie()), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(respond(officeOffer, "accept", deputy), ErrorCode.FORBIDDEN);
    assertError(respond(officeOffer, "accept", agent), ErrorCode.FORBIDDEN);
    get(RECEIVED + "/received", agent)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].canRespond").value(false));
    assertError(get(offersUrl(f), stranger.cookie()), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        get(offersUrl(f) + "/" + officeOffer + "/events", partner.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
    respond(officeOffer, "decline", partner.cookie()).andExpect(status().isOk());

    long memberOffer =
        offer(
            f,
            "{\"granteeOfficeId\":"
                + partner.officeId()
                + ",\"granteeMembershipId\":"
                + agentStaff.membership().getId()
                + ",\"shareItems\":[]}");
    assertError(respond(memberOffer, "accept", partner.cookie()), ErrorCode.RESOURCE_NOT_FOUND);
    get(RECEIVED + "/received?state=PENDING", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty());
    accept(memberOffer, agent);
  }

  @Test
  void 켜져_있으면_바로_허용은_막고_입력과_재시도를_확인한다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();

    assertError(
        mockMvc.perform(
            jsonPostAs(
                approvalUrl(f) + "/apply-grants",
                "{\"granteeOfficeId\":" + partner.officeId() + "}",
                f.cookie())),
        ErrorCode.FEATURE_NOT_OPEN);
    assertFieldError(
        mockMvc.perform(jsonPostAs(offersUrl(f), body(partner, "\"CUSTOMER\""), f.cookie())),
        "shareItems",
        "NOT_ALLOWED");
    assertError(
        mockMvc.perform(
            jsonPostAs(
                offersUrl(f),
                "{\"granteeOfficeId\":" + f.owner().office().getId() + ",\"shareItems\":[]}",
                f.cookie())),
        ErrorCode.APPLY_GRANT_TARGET_INVALID);
    JsonNode[] replies = new JsonNode[2];
    for (int i = 0; i < 2; i++) {
      replies[i] =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(offersUrl(f), body(partner, ""), f.cookie())
                          .header("Idempotency-Key", "offer-1"))
                  .andExpect(status().isCreated())
                  .andReturn());
    }
    assertThat(replies[1]).isEqualTo(replies[0]);
    assertThat(count("SELECT count(*) FROM visit_cobrokerage_offer")).isEqualTo(1);
  }

  @Test
  void 시도로_시작하지_않는_주소는_수락_전에_지역을_비운다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 77 지하 1층' WHERE id = ?", f.propertyId());
    offer(f, body(partner, ""));

    get(RECEIVED + "/received", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].region").value(""));
  }

  private record SharedVisit(RequestFixture f, Partner partner, long offerId, long visitId) {}

  private SharedVisit confirmedVisit(String shareItems) throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    return confirmedVisit(f, partner, offer(f, body(partner, shareItems)));
  }

  private SharedVisit confirmedVisit(RequestFixture f, Partner partner, long offerId)
      throws Exception {
    accept(offerId, partner.cookie());
    long id =
        createCoordination(
                partner.cookie(),
                insertCustomer(partner.officeId(), partner.membershipId(), "박수요"),
                null,
                today(),
                today().plusDays(10),
                f.propertyId())
            .get("coordinationId")
            .longValue();
    long candidateId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?", Long.class, id);
    submitCustomerSlots(partner.cookie(), id, visitDay(), 10, 16);
    setCoordinationStatus(id, "FINAL_CONFIRMATION_REQUIRED");
    long requestId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(id),
                            requestBody(candidateId, visitDay(), "10:00", "10:30"),
                            partner.cookie()))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();
    selectNow(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), requestId)
        .andExpect(status().isOk());
    return new SharedVisit(f, partner, offerId, id);
  }

  private String content(String url, Cookie cookie) throws Exception {
    return get(url, cookie)
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void 상세주소를_공유하지_않으면_방문을_확정해도_어느_화면에서도_보이지_않는다() throws Exception {
    SharedVisit v = confirmedVisit("\"PRICE\"");
    Cookie cookie = v.partner().cookie();

    get(coordinationUrl(v.visitId()), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CONFIRMED"))
        .andExpect(jsonPath("$.candidateProperties[0].grantId").isNumber())
        .andExpect(jsonPath("$.candidateProperties[0].grantState").value("ACTIVE"))
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddress").value("서울 강남구 시험로 77"))
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
    for (String url :
        new String[] {
          "/api/visit-coordinations",
          coordinationUrl(v.visitId()) + "/confirmation-messages",
          "/api/tasks",
          "/api/notifications",
          "/api/home",
          "/api/home/calendar?date=" + visitDay()
        }) {
      assertThat(content(url, cookie)).as(url).doesNotContain("1203호", "이수요");
    }
  }

  @Test
  void 공유한_상세주소는_확정된_방문에서만_보이고_협업이_끝나면_가린다() throws Exception {
    SharedVisit v = confirmedVisit("\"ADDRESS_DETAIL\"");
    Cookie cookie = v.partner().cookie();
    get(coordinationUrl(v.visitId()), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").value("101동 1203호"));

    respond(v.offerId(), "withdraw", cookie).andExpect(status().isOk());

    get(coordinationUrl(v.visitId()), cookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduleItems[0].result").value("SCHEDULED"))
        .andExpect(jsonPath("$.candidateProperties[0].grantId").isNumber())
        .andExpect(jsonPath("$.candidateProperties[0].grantState").value("REVOKED"))
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
  }

  private Partner colleague(Partner partner, OfficeMembershipRole role) {
    TestData.Staff staff = staffIn(partner.staff().office(), role);
    return new Partner(staff, cookieOf(staff));
  }

  private ResultActions detailSeenBy(SharedVisit v, Partner viewer) throws Exception {
    return get(coordinationUrl(v.visitId()), viewer.cookie()).andExpect(status().isOk());
  }

  @Test
  void 직원_한_명에게_제안한_상세주소는_그_직원과_대표에게만_보인다() throws Exception {
    RequestFixture f = owner();
    Partner owner = partner();
    Partner chosen = colleague(owner, OfficeMembershipRole.AGENT);
    Partner other = colleague(owner, OfficeMembershipRole.AGENT);
    long offerId =
        offer(
            f,
            "{\"granteeOfficeId\":"
                + owner.officeId()
                + ",\"granteeMembershipId\":"
                + chosen.membershipId()
                + ",\"shareItems\":[\"ADDRESS_DETAIL\"]}");
    SharedVisit v = confirmedVisit(f, chosen, offerId);

    for (Partner allowed : new Partner[] {chosen, owner}) {
      detailSeenBy(v, allowed)
          .andExpect(
              jsonPath("$.candidateProperties[0].propertyAddressDetail").value("101동 1203호"));
    }
    detailSeenBy(v, other)
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddress").value("서울 강남구 시험로 77"))
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
  }

  @Test
  void 사무소에_제안한_상세주소는_소속_공인중개사에게_보이고_중개보조원에게는_가린다() throws Exception {
    SharedVisit v = confirmedVisit("\"ADDRESS_DETAIL\"");
    Partner agent = colleague(v.partner(), OfficeMembershipRole.AGENT);
    Partner deputy = colleague(v.partner(), OfficeMembershipRole.DEPUTY);
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        deputy.membershipId(),
        v.visitId());

    detailSeenBy(v, agent)
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").value("101동 1203호"));
    detailSeenBy(v, deputy)
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
  }

  @Test
  void 소유_사무소_자료를_파기해도_남은_허용에서_공유하지_않은_상세주소를_보이지_않는다() throws Exception {
    SharedVisit v = confirmedVisit("\"PRICE\"");

    purger.execute(v.f().owner().office().getId(), Instant.now());

    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM visit_cobrokerage_offer", Long.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT offer_address_scope FROM visit_property_apply_grant", String.class))
        .containsExactly("HIDDEN");
    detailSeenBy(v, v.partner())
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
  }

  @Test
  void 제안으로_생긴_허용에_공유_범위가_없으면_상세주소를_가린다() throws Exception {
    SharedVisit v = confirmedVisit("\"ADDRESS_DETAIL\"");
    jdbcTemplate.update("UPDATE visit_property_apply_grant SET offer_address_scope = NULL");

    detailSeenBy(v, v.partner())
        .andExpect(jsonPath("$.candidateProperties[0].propertyAddressDetail").doesNotExist());
  }

  @Test
  void 매물을_보관했다가_되살려도_지난_제안은_다시_열리지_않는다() throws Exception {
    RequestFixture f = owner();
    Partner partner = partner();
    long offerId = offer(f, body(partner, ""));
    cancel(f.cookie(), f.coordinationId(), "{\"reason\":\"매물 거래 종료\"}").andExpect(status().isOk());
    mockMvc
        .perform(deleteAs("/api/properties/" + f.propertyId(), f.cookie()))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(jsonPostAs("/api/properties/" + f.propertyId() + "/restore", "{}", f.cookie()))
        .andExpect(status().isOk());

    get(RECEIVED + "/received", partner.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].state").value("EXPIRED"));
    assertError(respond(offerId, "accept", partner.cookie()), ErrorCode.INVALID_TRANSITION);
    get(offersUrl(f) + "/" + offerId + "/events", f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[*].eventType", contains("OFFERED", "EXPIRED")));
  }
}
