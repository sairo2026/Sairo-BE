package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItems;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.service.CustomerConsultationService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class OfficeSubprocessingRestrictionIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/offices/current/subprocessing-consent";

  @MockitoSpyBean private CustomerConsultationService consultations;

  @DynamicPropertySource
  static void restrictionPolicy(DynamicPropertyRegistry registry) {
    LocalDate today = LocalDate.now();
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> true);
    registry.add(
        "sairo.privacy.subprocessing-consent.post-grace-policy",
        () -> "RESTRICT_NEW_CUSTOMER_DATA_WRITES");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.minusDays(10).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.plusDays(20).toString());
  }

  @BeforeEach
  void publishDocuments() {
    long operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('restrict-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
    for (String docType : new String[] {"PROCESSING_OUTSOURCING", "SUBPROCESSORS"}) {
      jdbcTemplate.update(
          "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
              + " requires_consent, effective_at, published_at, created_by_operator_id,"
              + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, '2.0',"
              + " 'PUBLISHED', ?, '요약', true, now() - interval '2 hours', now(), ?, ?, ?)",
          docType,
          docType + " 2.0 본문",
          operatorId,
          operatorId,
          operatorId);
    }
  }

  private static String consent(String purposes) {
    return "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\",\"copyVersion\":\""
        + com.sairo.be.domain.legal.service.SubprocessingConsentCopy.VERSION
        + "\",\"purposeCodes\":"
        + purposes
        + "}";
  }

  private void createCustomerRaw(Cookie cookie, long managerId, int expected) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers", customerBody("제한 시험", "010-7777-0001", managerId, ""), cookie))
        .andExpect(status().is(expected));
  }

  private TestData.Staff approvedStaff(String reviewedAtSql) {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    insertRegistration(staff, "APPROVED", reviewedAtSql);
    return staff;
  }

  private void insertRegistration(TestData.Staff staff, String status, String reviewedAtSql) {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address,"
            + " applicant_registration_relation, resulting_office_id, reviewed_at)"
            + " VALUES (?, ?, 'INDIVIDUAL', '서울', ?, '1234567890', '사무소', '홍대표',"
            + " '010-0000-0000', '서울', '대표', ?, "
            + reviewedAtSql
            + ")",
        staff.user().getId(),
        status,
        "LIC-" + staff.office().getId(),
        staff.office().getId());
  }

  private void assertRestricted(TestData.Staff staff, boolean restricted) throws Exception {
    mockMvc
        .perform(authedGet(URL, cookieOf(staff)))
        .andExpect(jsonPath("$.restricted").value(restricted));
  }

  @Test
  void 상담_요청의_사전_확인_뒤_철회가_완료되면_저장_트랜잭션에서_거절한다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    long customerId = createCustomer(cookie, "동시성 시험", null, owner.membership().getId());
    CountDownLatch servletCheckPassed = new CountDownLatch(1);
    CountDownLatch withdrawalCompleted = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              servletCheckPassed.countDown();
              assertThat(withdrawalCompleted.await(15, TimeUnit.SECONDS)).isTrue();
              return invocation.callRealMethod();
            })
        .when(consultations)
        .create(any(), eq(customerId), any());

    try (var executor = Executors.newSingleThreadExecutor()) {
      try {
        var request =
            executor.submit(
                () ->
                    mockMvc.perform(
                        jsonPostAs(
                            "/api/customers/" + customerId + "/consultations",
                            "{\"occurredAt\":\""
                                + Instant.now()
                                + "\",\"content\":\"경합 시험\",\"consultationType\":\"FOLLOWUP\"}",
                            cookie)));
        assertThat(servletCheckPassed.await(15, TimeUnit.SECONDS)).isTrue();
        mockMvc
            .perform(
                jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie))
            .andExpect(status().isOk());
        withdrawalCompleted.countDown();
        assertError(request.get(15, TimeUnit.SECONDS), ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
      } finally {
        withdrawalCompleted.countDown();
      }
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_consultation WHERE customer_id = ?",
                Long.class,
                customerId))
        .isZero();
  }

  @Test
  void 시행_전에_등록했어도_시행_뒤_승인됐으면_신규로_보아_제한한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "UPDATE office SET created_at = now() - interval '200 days' WHERE id = ?",
        owner.office().getId());
    insertRegistration(owner, "APPROVED", "now() - interval '2 days'");

    assertRestricted(owner, true);
    createCustomerRaw(cookieOf(owner), owner.membership().getId(), 403);
  }

  @Test
  void 시행_전에_승인된_사무소는_등록이_최근이어도_유예를_따른다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    insertRegistration(owner, "APPROVED", "now() - interval '100 days'");

    assertRestricted(owner, false);
    createCustomerRaw(cookieOf(owner), owner.membership().getId(), 201);
  }

  @Test
  void 승인_기록이_없는_사무소는_신규로_보지_않고_유예를_따른다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);

    assertRestricted(owner, false);
    createCustomerRaw(cookieOf(owner), owner.membership().getId(), 201);
  }

  @Test
  void 시행일_뒤_승인된_신규_사무소는_동의_전까지_고객_쓰기가_403이고_조회와_동의_화면은_열려_있다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    long managerId = owner.membership().getId();

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers", customerBody("제한 시험", "010-7777-0001", managerId, ""), cookie)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    mockMvc.perform(authedGet("/api/customers", cookie)).andExpect(status().isOk());
    for (String[] query :
        new String[][] {
          {"/api/customers/slice", "{\"criteria\":{}}"},
          {"/api/field-search", "{\"query\":\"제한 시험\"}"},
          {"/api/property-buildings/slice", "{}"},
          {"/api/property-buildings/units", "{\"address\":\"서울\"}"}
        }) {
      mockMvc.perform(jsonPostAs(query[0], query[1], cookie)).andExpect(status().isOk());
    }
    mockMvc
        .perform(authedGet(URL, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.restricted").value(true))
        .andExpect(jsonPath("$.effectiveOn").value(LocalDate.now().minusDays(10).toString()));

    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    createCustomerRaw(cookie, managerId, 201);
    mockMvc.perform(authedGet(URL, cookie)).andExpect(jsonPath("$.restricted").value(false));
  }

  @Test
  void 고객_저장이_제한되면_삭제_안내도_복원할_수_없다고_답하고_동의한_뒤에는_복원할_수_있다고_답한다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long customer = insertCustomer(office, owner.membership().getId(), "연결된 고객");
    long property = createProperty(cookie, "임시", categoryIdOf("OFFICETEL"));
    linkOwnerOccupant(office, property, customer, "OWNER", "2024-01-01");
    String effect = "/api/deletion-effects/customers/" + customer;
    String restore = "/api/customers/" + customer + "/restore";

    mockMvc
        .perform(authedGet(effect, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.restorable").value(false))
        .andExpect(jsonPath("$.message").value(containsString("복원할 수 없습니다.")));
    mockMvc
        .perform(authedGet("/api/deletion-effects/properties/" + property, cookie))
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(jsonPath("$.restorable").value(true));
    mockMvc
        .perform(deleteAs("/api/customers/" + customer + "?expectedEffect=ARCHIVE", cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(authedGet(effect, cookie))
        .andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"))
        .andExpect(jsonPath("$.restorable").value(false))
        .andExpect(jsonPath("$.message").value(containsString("복원할 수 없습니다.")));
    assertError(
        mockMvc.perform(jsonPostAs(restore, "{}", cookie)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);

    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet(effect, cookie))
        .andExpect(jsonPath("$.effect").value("ALREADY_ARCHIVED"))
        .andExpect(jsonPath("$.restorable").value(true));
    mockMvc.perform(jsonPostAs(restore, "{}", cookie)).andExpect(status().isOk());
  }

  @Test
  void 경로를_바꿔도_제한을_우회하지_못한다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    String body = customerBody("제한 시험", "010-7777-0009", owner.membership().getId(), "");
    long before = jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class);

    for (String path :
        new String[] {
          "/api/customers/", "/API/customers", "/api/Customers", "/api/customers;x=1"
        }) {
      int code =
          mockMvc.perform(jsonPostAs(path, body, cookie)).andReturn().getResponse().getStatus();
      assertThat(code).isBetween(400, 499);
    }

    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class))
        .isEqualTo(before);
  }

  @Test
  void 이행_기간_안의_기존_사무소는_동의_없이도_쓸_수_있고_필수_철회는_즉시_제한한다() throws Exception {
    var owner = approvedStaff("now() - interval '100 days'");
    Cookie cookie = cookieOf(owner);
    long managerId = owner.membership().getId();

    createCustomerRaw(cookie, managerId, 201);

    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    createCustomerRaw(cookie, managerId, 201);

    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie))
        .andExpect(status().isOk());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers", customerBody("제한 시험", "010-7777-0002", managerId, ""), cookie)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    mockMvc.perform(authedGet("/api/customers", cookie)).andExpect(status().isOk());

    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    createCustomerRaw(cookie, managerId, 201);
  }

  @Test
  void 철회와_재동의_직후_같은_세션의_간략_조회와_표시_이력에_최신_원장이_반영된다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    Cookie staff = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    String grant = consent("[\"SERVICE_INFRA\"]");
    String revoke = "{\"purposeCodes\":[\"SERVICE_INFRA\"]}";
    mockMvc.perform(jsonPostAs(URL, grant, cookie)).andExpect(status().isOk());
    assertAccess(staff, false);
    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals?view=display", revoke, cookie))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.status.restricted").value(true))
        .andExpect(jsonPath("$.status.purposes[0].state").value("WITHDRAWN"))
        .andExpect(
            jsonPath(
                "$.status.allowedTasks",
                hasItems("VIEW", "EXPORT", "RETURN", "CONSENT_WITHDRAWAL")));
    assertAccess(staff, true);
    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals", revoke, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(false));
    mockMvc
        .perform(jsonPostAs(URL + "?view=display", grant, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status.restricted").value(false))
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"));
    assertAccess(staff, false);
    mockMvc
        .perform(authedGet(URL + "/events?view=display", cookie))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.items.length()").value(3))
        .andExpect(jsonPath("$.items[0].eventType").value("CONSENT"))
        .andExpect(jsonPath("$.items[1].eventType").value("WITHDRAWAL"))
        .andExpect(jsonPath("$.items[2].eventType").value("CONSENT"))
        .andExpect(jsonPath("$.items[0].id").doesNotHaveJsonPath());
  }

  private void assertAccess(Cookie staff, boolean restricted) throws Exception {
    mockMvc
        .perform(authedGet(URL + "?view=access", staff))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.length()").value(4))
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.open").value(true))
        .andExpect(jsonPath("$.canManage").value(false))
        .andExpect(jsonPath("$.restricted").value(restricted));
  }

  @Test
  void 다른_사무소의_동의는_이_사무소의_제한을_풀지_않는다() throws Exception {
    var consented = approvedStaff("now()");
    var other = approvedStaff("now()");
    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookieOf(consented)))
        .andExpect(status().isOk());

    createCustomerRaw(cookieOf(consented), consented.membership().getId(), 201);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers",
                customerBody("제한 시험", "010-7777-0003", other.membership().getId(), ""),
                cookieOf(other))),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
  }

  @Test
  void 제한_중_기존_연락처_정정과_삭제는_허용하고_새_연락처_저장은_막는다() throws Exception {
    var owner = approvedStaff("now() - interval '100 days'");
    Cookie cookie = cookieOf(owner);
    long id = createCustomer(cookie, "정정 시험", "010-7777-0191", owner.membership().getId());
    String path = "/api/customers/" + id;
    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie))
        .andExpect(status().isOk());

    assertError(
            mockMvc.perform(
                jsonPatchAs(
                    path, "{\"email\":\"new@example.invalid\"}", cookie, customerVersion(id))),
            ErrorCode.SUBPROCESSING_CONSENT_REQUIRED)
        .andExpect(jsonPath("$.restrictedKind").value("CUSTOMER_DATA_SAVE"));
    mockMvc
        .perform(jsonPatchAs(path, "{\"phone\":\"010-7777-0192\"}", cookie, customerVersion(id)))
        .andExpect(status().isOk());
    mockMvc
        .perform(jsonPatchAs(path, "{\"phone\":null}", cookie, customerVersion(id)))
        .andExpect(status().isOk());
    assertThat(jdbcTemplate.queryForMap("SELECT phone, email FROM customer WHERE id = ?", id))
        .containsEntry("phone", null)
        .containsEntry("email", null);
  }

  @Test
  void 재위탁_동의_철회_후_계약_초안의_기존_당사자_정정과_삭제만_허용한다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());

    long customerId = createCustomer(cookie, "연결 시험", null, owner.membership().getId());
    long propertyId = createProperty(cookie, "계약 초안 시험", categoryIdOf("APARTMENT"));
    long draftId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/properties/" + propertyId + "/contracts/drafts",
                            """
                            {"dealType":"SALE","managingMembershipId":%d,
                             "sellerLandlordParties":[{"name":"매도인","phone":"010-7777-0191"}],
                             "buyerTenantParties":[{"name":"매수인"}]}
                            """
                                .formatted(owner.membership().getId()),
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("contractId")
            .longValue();
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var otherOffice = approvedStaff("now() - interval '100 days'");
    String draftPath = "/api/contracts/" + draftId + "/draft";
    long sellerId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM contract_party WHERE contract_id = ? AND side = 'SELLER_LANDLORD'",
            Long.class,
            draftId);
    long buyerId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM contract_party WHERE contract_id = ? AND side = 'BUYER_TENANT'",
            Long.class,
            draftId);
    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie))
        .andExpect(status().isOk());

    String addedBuyer = "{\"buyerTenantParties\":[{\"name\":\"매수인\"},{\"name\":\"새 매수인\"}]}";
    assertError(
        mockMvc.perform(jsonPatchAs(draftPath, addedBuyer, cookie, 1)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                draftPath,
                """
                {"sellerLandlordParties":[{"partyId":%d,"name":"다른 매도인","phone":"010-7777-0199"}]}
                """
                    .formatted(sellerId),
                cookie,
                1)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(
            jsonPatchAs(draftPath, "{\"buyerTenantParties\":[{\"name\":\"다른 매수인\"}]}", cookie, 1)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                draftPath,
                "{\"buyerTenantParties\":[{\"name\":\"매수인\",\"phone\":\"010-7777-0192\"}]}",
                cookie,
                1)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                draftPath,
                "{\"buyerTenantParties\":[{\"partyId\":%d,\"name\":\"매수인\",\"customerId\":%d}]}"
                    .formatted(buyerId, customerId),
                cookie,
                1)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(jsonPatchAs(draftPath, addedBuyer, cookieOf(otherOffice), 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPatchAs(draftPath, addedBuyer, cookieOf(deputy), 1)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                draftPath,
                "{\"sellerLandlordParties\":[{\"partyId\":%d,\"name\":\"매수인\"}]}"
                    .formatted(buyerId),
                cookie,
                1)),
        ErrorCode.INVALID_CONTRACT_PARTY);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT version, buyer_tenant_phone FROM contract WHERE id = ?", draftId))
        .containsEntry("version", 1L)
        .containsEntry("buyer_tenant_phone", null);

    mockMvc
        .perform(
            jsonPatchAs(
                draftPath,
                """
                {"sellerLandlordParties":[{"name":"매도인","phone":"010-7777-0193"}],
                 "buyerTenantParties":[{"partyId":%d,"name":"매수인 정정"}]}
                """
                    .formatted(buyerId),
                cookieOf(agent),
                1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(2));
    mockMvc
        .perform(jsonPatchAs(draftPath, "{\"sellerLandlordParties\":[],\"memo\":null}", cookie, 2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(3));
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT side, name, phone, customer_id FROM contract_party WHERE contract_id = ?",
                draftId))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row)
                  .containsEntry("side", "BUYER_TENANT")
                  .containsEntry("name", "매수인 정정")
                  .containsEntry("phone", null)
                  .containsEntry("customer_id", null);
            });
  }

  @Test
  void 재위탁_동의_철회_후_체결_계약_정정은_기존_당사자와_이력을_보존한다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());
    long propertyId = createProperty(cookie, "체결 계약 시험", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET address = ? WHERE id = ?", "서울시 마포구 합정동 1", propertyId);
    LocalDate signedOn = TimeRules.displayDate(Instant.now()).minusDays(5);
    LocalDate balanceDue = signedOn.plusDays(20);
    long contractId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/properties/" + propertyId + "/contracts",
                            """
                            {"dealType":"SALE","managingMembershipId":%d,"signedDate":"%s",
                             "salePrice":500000000,"balanceDueDate":"%s",
                             "sellerLandlordParties":[{"name":"기존 매도인","phone":"010-7777-0191"},
                                                     {"name":"중복 입력"}],
                             "buyerTenantParties":[{"name":"기존 매수인"}]}
                            """
                                .formatted(owner.membership().getId(), signedOn, balanceDue),
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("contractId")
            .longValue();
    String contractPath = "/api/contracts/" + contractId;
    var detail =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet(contractPath, cookie))
                .andExpect(status().isOk())
                .andReturn());
    long sellerId = detail.get("sellerLandlordParties").get(0).get("partyId").longValue();
    long removedId = detail.get("sellerLandlordParties").get(1).get("partyId").longValue();
    long buyerId = detail.get("buyerTenantParties").get(0).get("partyId").longValue();
    long revisionId = detail.get("currentRevisionId").longValue();
    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie))
        .andExpect(status().isOk());

    String corrections = contractPath + "/corrections";
    String correction =
        """
        {"baseRevisionId":%d,"reason":"오기록 정정","effectiveAt":"%s","dealType":"SALE",
         "signedDate":"%s","salePrice":500000000,"balanceDueDate":"%s",
         "balanceDueDatePendingReason":null,"depositAmount":null,"monthlyRentAmount":null,
         "leaseStartDate":null,"leaseEndDate":null,
         "sellerLandlordParties":[{"partyId":%d,"sequenceNo":1,"name":"기존 매도인 정정","phone":null}%s],
         "buyerTenantParties":[{"partyId":%d,"sequenceNo":1,"name":"기존 매수인"%s}]}
        """;
    String effectiveAt = TimeRules.toDisplayOffset(Instant.now().minusSeconds(60)).toString();
    String addSeller =
        correction.formatted(
            revisionId,
            effectiveAt,
            signedOn,
            balanceDue,
            sellerId,
            ",{\"sequenceNo\":2,\"name\":\"새 매도인\"}",
            buyerId,
            "");
    String addPhone =
        correction.formatted(
            revisionId,
            effectiveAt,
            signedOn,
            balanceDue,
            sellerId,
            "",
            buyerId,
            ",\"phone\":\"010-7777-0192\"");
    for (String body : new String[] {addSeller, addPhone}) {
      assertError(
          mockMvc.perform(jsonPostAs(corrections, body, cookie).header("If-Match", 1)),
          ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    }
    mockMvc
        .perform(authedGet(contractPath, cookie))
        .andExpect(jsonPath("$.version").value(1))
        .andExpect(jsonPath("$.currentRevisionId").value(revisionId))
        .andExpect(jsonPath("$.sellerLandlordParties.length()").value(2));

    String correctExisting =
        correction.formatted(
            revisionId, effectiveAt, signedOn, balanceDue, sellerId, "", buyerId, "");
    mockMvc
        .perform(jsonPostAs(corrections, correctExisting, cookie).header("If-Match", 1))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.revisionNo").value(2))
        .andExpect(jsonPath("$.version").value(2));
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT name, phone, removed_at FROM contract_party WHERE id = ?", sellerId))
        .containsEntry("name", "기존 매도인 정정")
        .containsEntry("phone", null)
        .containsEntry("removed_at", null);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT removed_at IS NOT NULL FROM contract_party WHERE id = ?",
                Boolean.class,
                removedId))
        .isTrue();
  }

  @Test
  void 필수_동의_문서가_없어도_신규_사무소_제한을_유지한다() throws Exception {
    var owner = approvedStaff("now()");
    jdbcTemplate.update("DELETE FROM policy_document WHERE doc_type = 'SUBPROCESSORS'");
    Cookie cookie = cookieOf(owner);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers",
                customerBody("제한 시험", null, owner.membership().getId(), ""),
                cookie)),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    mockMvc.perform(authedGet("/api/customers", cookie)).andExpect(status().isOk());
  }

  private record Endpoint(String method, String path) {}

  private static final java.util.List<Endpoint> RESTRICTED =
      java.util.List.of(
          new Endpoint("POST", "/api/customers"),
          new Endpoint("POST", "/api/customers/1/consultations"),
          new Endpoint("POST", "/api/customers/1/demand-conditions"),
          new Endpoint("POST", "/api/customers/1/property-interests"),
          new Endpoint("POST", "/api/customers/1/restore"),
          new Endpoint("POST", "/api/properties/1/owner-occupants"),
          new Endpoint("POST", "/api/properties/1/access-approvals"),
          new Endpoint("PUT", "/api/properties/1/access-approvals/1/approver-conditions/proxy"),
          new Endpoint("POST", "/api/properties/1/contracts"),
          new Endpoint("POST", "/api/properties/1/contracts/drafts"),
          new Endpoint("POST", "/api/contracts/1/renew"),
          new Endpoint("POST", "/api/import-batches/1/execute"),
          new Endpoint("POST", "/api/import-relations/preview"),
          new Endpoint("POST", "/api/import-relations/confirm"),
          new Endpoint("POST", "/api/import-batches/1/retry-failed"),
          new Endpoint("POST", "/api/import-support-requests"),
          new Endpoint("POST", "/api/visit-coordinations"),
          new Endpoint("POST", "/api/visit-coordinations/1/clone"),
          new Endpoint("POST", "/api/visit-coordinations/1/customer-link"),
          new Endpoint("POST", "/api/properties/1/access-approvals/1/approver-property-link"));

  private static final java.util.List<Endpoint> ALLOWED =
      java.util.List.of(
          new Endpoint("PATCH", "/api/customers/1"),
          new Endpoint("PATCH", "/api/customer-consultations/1"),
          new Endpoint("PATCH", "/api/contracts/1/draft"),
          new Endpoint("DELETE", "/api/customers/1"),
          new Endpoint("POST", "/api/customers/merge"),
          new Endpoint("POST", "/api/properties"),
          new Endpoint("POST", "/api/visit-coordinations/1/customer-link/reissue"),
          new Endpoint("DELETE", "/api/properties/1/access-approvals/1/approver-property-link"),
          new Endpoint("POST", "/api/visit-coordinations/1/cancel"),
          new Endpoint("POST", "/api/visit-coordinations/1/visit-requests"),
          new Endpoint("POST", "/api/visit-coordinations/1/confirmation-deliveries"),
          new Endpoint("POST", "/api/visit-coordinations/1/contact-records"),
          new Endpoint("POST", "/api/contracts/1/sign"),
          new Endpoint("POST", "/api/import-batches/1/cancel"));

  private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(
      Endpoint endpoint, Cookie cookie) {
    return switch (endpoint.method()) {
      case "PUT" -> jsonPutAs(endpoint.path(), "{}", cookie, null);
      case "PATCH" -> jsonPatchAs(endpoint.path(), "{}", cookie, 1);
      case "DELETE" -> deleteAs(endpoint.path(), cookie);
      default -> jsonPostAs(endpoint.path(), "{}", cookie);
    };
  }

  private org.springframework.test.web.servlet.RequestBuilder upload(String path, Cookie cookie) {
    var builder =
        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart(path)
            .file(
                new org.springframework.mock.web.MockMultipartFile(
                    "file", "a.pdf", "application/pdf", new byte[] {1}))
            .cookie(cookie)
            .cookie(new Cookie("XSRF-TOKEN", com.sairo.be.support.AuthFlowSupport.CSRF_VALUE))
            .header("X-XSRF-TOKEN", com.sairo.be.support.AuthFlowSupport.CSRF_VALUE);
    return builder;
  }

  @Test
  void 승인된_제한_목록의_쓰기만_403과_허용_업무_안내를_돌려주고_나머지는_막지_않는다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);

    for (Endpoint endpoint : RESTRICTED) {
      assertError(
              mockMvc.perform(request(endpoint, cookie)), ErrorCode.SUBPROCESSING_CONSENT_REQUIRED)
          .andExpect(jsonPath("$.consentPath").value("/api/offices/current/subprocessing-consent"))
          .andExpect(jsonPath("$.restrictedKind").exists())
          .andExpect(jsonPath("$.allowedTasks").isArray())
          .andExpect(jsonPath("$.allowedTasks[?(@ == 'VIEW')]").exists());
    }
    for (String path :
        new String[] {
          "/api/contracts/1/documents",
          "/api/contracts/1/documents/1/revision",
          "/api/import-batches"
        }) {
      assertError(mockMvc.perform(upload(path, cookie)), ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    }
    for (Endpoint endpoint : ALLOWED) {
      String body =
          mockMvc.perform(request(endpoint, cookie)).andReturn().getResponse().getContentAsString();
      assertThat(body).as(endpoint.toString()).doesNotContain("SUBPROCESSING_CONSENT_REQUIRED");
    }
  }

  @Test
  void 동의하면_제한_목록의_쓰기도_재위탁_제한_없이_처리한다() throws Exception {
    var owner = approvedStaff("now()");
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(jsonPostAs(URL, consent("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(status().isOk());

    for (Endpoint endpoint : RESTRICTED) {
      String body =
          mockMvc.perform(request(endpoint, cookie)).andReturn().getResponse().getContentAsString();
      assertThat(body).as(endpoint.toString()).doesNotContain("SUBPROCESSING_CONSENT_REQUIRED");
    }
  }
}
