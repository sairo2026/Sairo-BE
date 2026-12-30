package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.migration.sessions-enabled=false")
class ImportSessionsDisabledIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void 스위치가_꺼져_있으면_묶음과_큰_파일은_막히고_파일_하나_가져오기는_그대로_된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions").value(false))
        .andExpect(jsonPath("$.largeUpload").isEmpty());
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-sessions", "{}", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/import-uploads",
                "{\"fileName\":\"고객.csv\",\"size\":10,\"sha256\":\""
                    + "0".repeat(64)
                    + "\",\"targetType\":\"CUSTOMER\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    Long session =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_session (office_id, created_by_membership_id, created_at,"
                + " updated_at) VALUES (?, ?, now(), now()) RETURNING id",
            Long.class,
            owner.office().getId(),
            owner.membership().getId());
    assertError(
        mockMvc.perform(
            multipart("/api/import-batches")
                .file(new MockMultipartFile("file", "고객.csv", "text/csv", customerCsv("C-1,가람,,,")))
                .param("targetType", "CUSTOMER")
                .param("sessionId", String.valueOf(session))
                .cookie(cookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)),
        ErrorCode.RESOURCE_NOT_FOUND);
    for (String action : new String[] {"execute", "retry-failed"}) {
      assertError(
          mockMvc.perform(
              jsonPostAs("/api/import-sessions/" + session + "/" + action, "{}", cookie)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertThat(count("import_batch")).isZero();
    assertThat(count("import_upload")).isZero();

    long batch = readyCustomerBatch(cookie, "C-1,가람,,,");
    executeBatch(cookie, batch);

    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(1);
    mockMvc
        .perform(authedGet("/api/import-sessions/" + session, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.files.length()").value(0));
  }
}
