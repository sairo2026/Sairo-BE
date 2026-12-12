package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.privacy.guest-consent.enabled=true",
      "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789"
    })
class GuestPrivacyRightsIntegrationTest extends DeskIntegrationTestBase {

  private static final String URL = "/api/public/privacy-intakes";

  private record Links(TestData.Staff owner, String customerToken, String approverToken) {}

  private Links links() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "이권리");
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(
                cookie,
                customer,
                null,
                start,
                start.plusDays(10),
                newProperty(cookie),
                newProperty(cookie))
            .get("coordinationId")
            .longValue();
    String customerToken = issueToken(cookie, coordinationId);
    long propertyId = newProperty(cookie);
    long approvalId = registerApproval(cookie, propertyId, null, 1, 30);
    return new Links(owner, customerToken, issueApproverToken(cookie, propertyId, approvalId));
  }

  private static String body(String kind, String token, String requestType) {
    return "{\"linkKind\":\""
        + kind
        + "\",\"token\":\""
        + token
        + "\",\"requestType\":\""
        + requestType
        + "\",\"requesterRole\":\"SELF\",\"contactChannel\":\"EMAIL\","
        + "\"contact\":\"rights@example.test\",\"requestNote\":\"요청합니다\","
        + "\"acknowledgedNoticeVersion\":\""
        + NOTICE_VERSION
        + "\"}";
  }

  private ResultActions send(String body) throws Exception {
    return mockMvc.perform(AuthFlowSupport.jsonPost(URL, body));
  }

  private ResultActions lookup(String receiptCode) throws Exception {
    return mockMvc.perform(
        AuthFlowSupport.jsonPost(URL + "/status", "{\"receiptCode\":\"" + receiptCode + "\"}"));
  }

  private String receiptOf(ResultActions result) throws Exception {
    return AuthFlowSupport.json(result.andExpect(status().isCreated()).andReturn())
        .get("receiptCode")
        .asString();
  }

  @Test
  void 접수하면_확인_코드를_한_번_돌려주고_해시만_저장한다() throws Exception {
    Links links = links();

    var result = send(body("CUSTOMER", links.customerToken(), "ACCESS")).andReturn();
    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    JsonNode json = AuthFlowSupport.json(result);
    Set<String> keys = new HashSet<>();
    json.propertyNames().forEach(keys::add);
    assertThat(keys)
        .containsExactlyInAnyOrder(
            "receivedAt", "resultDueAt", "contactChannel", "maskedContact", "receiptCode");
    String code = json.get("receiptCode").asString();

    String stored =
        jdbcTemplate.queryForObject(
            "SELECT receipt_hash FROM legal_guest_privacy_intake", String.class);
    assertThat(stored).isEqualTo(HmacSupport.sha256Hex(code)).isNotEqualTo(code);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake WHERE contact_encrypted LIKE ?"
                    + " OR request_note LIKE ?",
                Integer.class,
                "%" + code + "%",
                "%" + code + "%"))
        .isZero();
  }

  @Test
  void 확인_코드로_본인_접수_한_건의_상태만_로그인_없이_조회한다() throws Exception {
    Links first = links();
    Links second = links();
    String firstCode = receiptOf(send(body("CUSTOMER", first.customerToken(), "DELETION")));
    String secondCode = receiptOf(send(body("CUSTOMER", second.customerToken(), "ACCESS")));

    lookup(firstCode)
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.requestType").value("DELETION"))
        .andExpect(jsonPath("$.status").value("RECEIVED"))
        .andExpect(jsonPath("$.verificationStatus").value("PENDING"))
        .andExpect(jsonPath("$.officeName").value(first.owner().office().getName()))
        .andExpect(jsonPath("$.closedAt").doesNotExist());
    lookup(secondCode)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestType").value("ACCESS"))
        .andExpect(jsonPath("$.officeName").value(second.owner().office().getName()));

    jdbcTemplate.update(
        "UPDATE legal_guest_privacy_intake SET status = 'CLOSED', closed_at = now(),"
            + " closed_reason = 'NOT_SUBJECT' WHERE receipt_hash = ?",
        HmacSupport.sha256Hex(firstCode));
    lookup(firstCode)
        .andExpect(jsonPath("$.status").value("CLOSED"))
        .andExpect(jsonPath("$.closedAt").exists());
  }

  @Test
  void 모르는_코드와_형식이_틀린_본문은_거절하고_조회는_접수를_바꾸지_않는다() throws Exception {
    Links links = links();
    String code = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));

    assertError(lookup("not-a-real-code"), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(lookup(code + "x"), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(
            AuthFlowSupport.jsonPost(
                URL + "/status", "{\"receiptCode\":\"" + code + "\",\"officeId\":1}"))
        .andExpect(status().isBadRequest());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake WHERE status = 'RECEIVED'",
                Integer.class))
        .isEqualTo(1);
  }

  @Test
  void 만료되거나_폐기된_링크로도_권리_요청을_접수한다() throws Exception {
    Links links = links();
    jdbcTemplate.update(
        "UPDATE visit_customer_link SET expires_at = now() - interval '1 minute',"
            + " issued_at = now() - interval '2 minutes'");
    jdbcTemplate.update(
        "UPDATE visit_approver_property_link SET expires_at = now() - interval '1 minute',"
            + " issued_at = now() - interval '2 minutes'");

    String customer = receiptOf(send(body("CUSTOMER", links.customerToken(), "ACCESS")));
    String approver = receiptOf(send(body("APPROVER_PROPERTY", links.approverToken(), "ACCESS")));
    lookup(customer).andExpect(status().isOk());
    lookup(approver).andExpect(status().isOk());

    jdbcTemplate.update("UPDATE visit_customer_link SET revoked_at = now()");
    send(body("CUSTOMER", links.customerToken(), "DELETION")).andExpect(status().isCreated());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake", Integer.class))
        .isEqualTo(3);
  }

  @Test
  void 알_수_없는_토큰은_만료와_상관없이_404이고_아무것도_남기지_않는다() throws Exception {
    links();

    assertError(
        send(body("CUSTOMER", "unknown-token-value", "ACCESS")), ErrorCode.PUBLIC_LINK_NOT_FOUND);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM legal_guest_privacy_intake", Integer.class))
        .isZero();
  }

  @Test
  void 동의_철회_요청_종류를_받고_다른_사무소_접수와_섞이지_않는다() throws Exception {
    Links first = links();
    Links second = links();

    String code = receiptOf(send(body("CUSTOMER", first.customerToken(), "CONSENT_WITHDRAWAL")));
    send(body("CUSTOMER", second.customerToken(), "ACCESS")).andExpect(status().isCreated());

    lookup(code)
        .andExpect(jsonPath("$.requestType").value("CONSENT_WITHDRAWAL"))
        .andExpect(jsonPath("$.officeName").value(first.owner().office().getName()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id FROM legal_guest_privacy_intake WHERE request_type ="
                    + " 'CONSENT_WITHDRAWAL'",
                Long.class))
        .isEqualTo(first.owner().office().getId());
  }
}
