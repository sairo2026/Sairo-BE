package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.import.large-upload-enabled=false")
class ImportLargeUploadDisabledIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void 큰_파일_올리기만_꺼져_있으면_묶음은_되고_조각_올리기는_시작되지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions").value(true))
        .andExpect(jsonPath("$.largeUpload").isEmpty());
    mockMvc
        .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
        .andExpect(status().isCreated());

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/import-uploads",
                "{\"fileName\":\"고객.csv\",\"size\":10,\"sha256\":\""
                    + "0".repeat(64)
                    + "\",\"targetType\":\"CUSTOMER\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(count("import_upload")).isZero();
  }

  @Test
  void 큰_파일_올리기를_끄면_나누던_올리기를_지금처럼_지울_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
        .andExpect(status().isCreated());
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_upload (office_id, membership_id, session_id, target_type,"
                + " file_name, file_size, file_sha256, part_bytes, part_count, status,"
                + " created_at, updated_at) SELECT office_id, created_by_membership_id, id,"
                + " 'CUSTOMER', '고객.csv', 10, repeat('0', 64), 10, 1, 'SPLITTING', now(), now()"
                + " FROM import_session RETURNING id",
            Long.class);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/import-uploads",
                "{\"fileName\":\"고객.csv\",\"size\":10,\"sha256\":\""
                    + "0".repeat(64)
                    + "\",\"targetType\":\"CUSTOMER\",\"confirmDuplicate\":true}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(deleteAs("/api/import-uploads/" + id, cookie))
        .andExpect(status().isNoContent());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM import_upload WHERE id = ?", String.class, id))
        .isEqualTo("CANCELLED");
  }
}
