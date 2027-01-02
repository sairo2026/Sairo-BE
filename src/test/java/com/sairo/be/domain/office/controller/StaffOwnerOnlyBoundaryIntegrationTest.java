package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.AuthFlowSupport.withCsrf;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
class StaffOwnerOnlyBoundaryIntegrationTest extends AuthIntegrationTestBase {

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  private TestData data() {
    return new TestData(appUserRepository, officeRepository, officeMembershipRepository);
  }

  private Cookie cookieOf(TestData.Staff staff) {
    return sessions.cookie(
        sessions.createMemberSession(staff.principal(), Instant.now(), Instant.now()));
  }

  private MockHttpServletRequestBuilder body(
      MockHttpServletRequestBuilder builder, String json, Cookie cookie) {
    return withCsrf(builder.contentType(MediaType.APPLICATION_JSON).content(json).cookie(cookie));
  }

  @Test
  void 직원은_AGENT와_DEPUTY_모두_결제_구독_사무소_관리_직원_관리에서_403이고_자료_이전은_공인중개사_본인_것만_열린다() throws Exception {
    TestData.Staff owner = data().approvedStaff(OfficeMembershipRole.OWNER);
    for (OfficeMembershipRole role :
        new OfficeMembershipRole[] {OfficeMembershipRole.AGENT, OfficeMembershipRole.DEPUTY}) {
      TestData.Staff staff =
          data()
              .approvedStaffIn(
                  owner.office(),
                  appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()),
                  role);
      Cookie cookie = cookieOf(staff);

      assertError(
          mockMvc.perform(get("/api/subscriptions/current").cookie(cookie)), ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(get("/api/billing/invoices").cookie(cookie)), ErrorCode.FORBIDDEN);
      assertError(mockMvc.perform(get("/api/billing/plans").cookie(cookie)), ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/subscriptions/billing-key/session", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(withCsrf(delete("/api/subscriptions/billing-key").cookie(cookie))),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/subscriptions/purchase-consent", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/subscriptions/first-payment", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/subscriptions/cancel", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/refund-requests", "{}", cookie)), ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(
              jsonPost("/api/subscriptions/launch-paid-promotion/contract", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(
              jsonPost("/api/subscriptions/launch-paid-promotion/consent", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(body(put("/api/billing/tax-recipient"), "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(
              body(
                  org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(
                      "/api/offices/current"),
                  "{}",
                  cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/office-change-requests", "{}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(
              jsonPost(
                  "/api/offices/current/memberships/invite",
                  "{\"email\":\"a@example.com\"}",
                  cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/memberships/1/approve", "", cookie)), ErrorCode.FORBIDDEN);
      if (role == OfficeMembershipRole.AGENT) {
        mockMvc.perform(get("/api/import-batches").cookie(cookie)).andExpect(status().isOk());
      } else {
        assertError(
            mockMvc.perform(get("/api/import-batches").cookie(cookie)), ErrorCode.FORBIDDEN);
      }
      assertError(
          mockMvc.perform(jsonPost("/api/import-batches/1/execute", "{}", cookie)),
          role == OfficeMembershipRole.AGENT ? ErrorCode.RESOURCE_NOT_FOUND : ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(jsonPost("/api/import-support-requests/1/accept-quote", "{}", cookie)),
          ErrorCode.FORBIDDEN);
    }
  }
}
