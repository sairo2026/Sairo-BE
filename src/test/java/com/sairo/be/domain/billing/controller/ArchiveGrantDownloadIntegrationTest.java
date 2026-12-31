package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ExportGenerationService;
import com.sairo.be.global.port.prod.SignedObjectStorageConfiguration;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(SignedObjectStorageConfiguration.class)
class ArchiveGrantDownloadIntegrationTest extends GrantTestBase {

  @Autowired private ExportGenerationService exportGeneration;

  @Test
  void 구독이_끝나고_탈퇴한_뒤에도_보관_자료를_끝까지_받고_브라우저에_남기지_않는다() throws Exception {
    Holder holder = emailHolder();
    long officeId = holder.former().office().getId();
    long grantId = archiveGrant(officeId, holder.user().getId());
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at) VALUES (?, 'SOLO', 'ENDED',"
            + " now() - interval '60 days') ON CONFLICT (office_id) DO UPDATE SET status ="
            + " 'ENDED', ended_at = EXCLUDED.ended_at",
        officeId);
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'REVOKED', revoked_at = now(), revoked_by_type ="
            + " 'SELF' WHERE id = ?",
        holder.former().membership().getId());
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        holder.user().getId());

    Cookie cookie = grantSession("/api/grant-auth/archive", grantId, "EMAIL", PASSWORD);
    String base = "/api/archive-grants/" + grantId + "/documents/export";
    long exportId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(postRequest(base, "").apply(cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("exportId")
            .asLong();
    assertThat(exportGeneration.generatePending()).isEqualTo(1);
    String link =
        AuthFlowSupport.json(
                mockMvc
                    .perform(getRequest(base + "s/" + exportId).apply(cookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("COMPLETED"))
                    .andReturn())
            .get("downloadUrl")
            .asString();

    HttpResponse<byte[]> file = SignedObjectStorageConfiguration.open(link);
    assertThat(file.statusCode()).isEqualTo(200);
    assertThat(file.headers().allValues("Cache-Control")).containsExactly("private, no-store");
    assertThat(file.headers().allValues("Content-Type")).containsExactly("application/zip");
    assertThat(SignedObjectStorageConfiguration.zipEntries(file.body()))
        .contains("data/contract.csv", "data/contract_document.csv");
  }
}
