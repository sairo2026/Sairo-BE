package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitSelectionTestBase;
import java.time.Instant;
import org.junit.jupiter.api.Test;

@IntegrationTest
class DirectVisitRecordDisabledIntegrationTest extends VisitSelectionTestBase {

  @Test
  void 스위치가_꺼져_있으면_직접_기록과_고객_연결이_닫혀_있고_목록이_이를_알린다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long property = newProperty(cookie);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                    "/api/visit-coordinations/direct-records",
                    "{\"visits\":[{\"propertyId\":"
                        + property
                        + ",\"visitedAt\":\""
                        + Instant.now().minusSeconds(60)
                        + "\"}]}",
                    cookie)
                .header("Idempotency-Key", "closed-1")),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                    "/api/visit-coordinations/1/direct-record/customers",
                    "{\"customerIds\":[1]}",
                    cookie)
                .header("If-Match", "1")),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(authedGet("/api/visit-coordinations", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.directRecordEnabled").value(false));
  }
}
