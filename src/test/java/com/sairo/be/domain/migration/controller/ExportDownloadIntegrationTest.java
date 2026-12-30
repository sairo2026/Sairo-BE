package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.prod.SignedObjectStorageConfiguration;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(SignedObjectStorageConfiguration.class)
class ExportDownloadIntegrationTest extends ExportIntegrationTestBase {

  @Test
  void 구독이_끝난_사무소도_반환기간에는_내보낸_파일을_끝까지_받고_브라우저에_남기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at) VALUES (?, 'SOLO', 'ENDED',"
            + " now() - interval '1 day') ON CONFLICT (office_id) DO UPDATE SET status = 'ENDED',"
            + " ended_at = EXCLUDED.ended_at",
        owner.office().getId());
    long exportId = createExport(cookie, tablesBody("CUSTOMER"));

    String link =
        body(getExport(cookie, exportId).andExpect(status().isOk())).get("downloadUrl").asString();

    HttpResponse<byte[]> file = SignedObjectStorageConfiguration.open(link);
    assertThat(file.statusCode()).isEqualTo(200);
    assertThat(file.headers().allValues("Cache-Control")).containsExactly("private, no-store");
    assertThat(file.headers().allValues("Content-Type")).containsExactly("application/zip");
    assertThat(SignedObjectStorageConfiguration.zipEntries(file.body())).isNotEmpty();
  }
}
