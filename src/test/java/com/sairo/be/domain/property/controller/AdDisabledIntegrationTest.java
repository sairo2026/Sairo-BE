package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.AdSyncService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class AdDisabledIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private AdSyncService sync;

  @Test
  void 기본은_꺼져_있어_빈_목록만_주고_나머지는_막는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long property = createProperty(cookie, "매물", categoryIdOf("APARTMENT"));
    mockMvc
        .perform(authedGet("/api/ad-channels", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.channels").isEmpty());
    for (String url :
        List.of(
            "/api/ad-postings",
            "/api/ad-postings/1",
            "/api/ad-postings/1/inflows",
            "/api/ad-channels/reconciliation?month=2027-01",
            "/api/properties/" + property + "/ad-profile",
            "/api/properties/" + property + "/ad-preview?dealType=SALE")) {
      assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.FEATURE_NOT_OPEN);
    }
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/ad-channels", "{\"name\":\"가\",\"format\":\"FIELDS\"}", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(jsonPostAs("/api/ad-postings/1/export", "", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/ad-postings",
                "{\"propertyId\":1,\"channelId\":1,\"dealType\":\"SALE\",\"previewToken\":\"x\"}",
                cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(sync.dueForCheck()).isEmpty();
  }
}
