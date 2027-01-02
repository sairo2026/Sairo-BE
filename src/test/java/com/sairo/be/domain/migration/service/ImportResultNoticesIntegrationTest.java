package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.notification.import-result.enabled=true")
class ImportResultNoticesIntegrationTest extends ImportIntegrationTestBase {

  private static final String SESSIONS = "/api/import-sessions";

  @Autowired private ImportResultNotices notices;
  private TestData.Staff agent;
  private Cookie cookie;

  @BeforeEach
  void prepare() {
    agent = staffIn(newStaff(OfficeMembershipRole.OWNER).office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(agent);
  }

  private List<String> told() {
    return jdbcTemplate.queryForList(
        "SELECT recipient_user_id || ' ' || notification_type || ' ' || target_type || ' ' ||"
            + " message FROM notification WHERE notification_type = 'EXPORT_SCHEDULE' ORDER BY id",
        String.class);
  }

  private String line(String message) {
    return agent.user().getId() + " EXPORT_SCHEDULE NONE " + message;
  }

  private long session(byte[]... files) throws Exception {
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs(SESSIONS, "{\"name\":\"합성 묶음\"}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    long[] batches = new long[files.length];
    for (int i = 0; i < files.length; i++) {
      batches[i] =
          AuthFlowSupport.json(
                  mockMvc
                      .perform(
                          multipart("/api/import-batches")
                              .file(
                                  new MockMultipartFile(
                                      "file", "비밀자료.csv", "application/octet-stream", files[i]))
                              .param("targetType", "CUSTOMER")
                              .param("sessionId", String.valueOf(id))
                              .cookie(cookie)
                              .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                              .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                      .andExpect(status().isOk())
                      .andReturn())
              .get("batchId")
              .longValue();
      confirmMapping(cookie, batches[i], CUSTOMER_MAPPING);
    }
    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/execute", sessionFiles(batches), cookie))
        .andExpect(status().isOk());
    return id;
  }

  @Test
  void 파일_하나를_끝내면_실행한_사람에게_줄_수만_알린다() throws Exception {
    executeBatch(cookie, readyCustomerBatch(cookie, "C-1,가람,01012345678,,", "C-2,,,,"));
    executeBatch(cookie, readyCustomerBatch(cookie, "C-3,나래,,,"));
    executeBatch(cookie, readyCustomerBatch(cookie, "C-4,,,,"));

    assertThat(told())
        .containsExactly(
            line("가져오기가 끝났습니다. 1줄을 저장했고 실패는 1줄입니다. 가져오기 화면에서 확인해 주세요."),
            line("가져오기가 끝났습니다. 1줄을 저장했고 실패는 0줄입니다."),
            line("가져오기를 끝내지 못했습니다. 0줄을 저장했고 실패는 1줄입니다. 가져오기 화면에서 확인해 주세요."));
    assertThat(notices.tellSessions()).isZero();
  }

  @Test
  void 묶음은_파일마다_알리지_않고_끝난_뒤_한_번만_알린다() throws Exception {
    notices.tellSessions();
    long id = session(customerCsv("C-1,가람,,,"), customerCsv("C-2,나래,,,", "C-3,,,,"));

    assertThat(told()).isEmpty();
    assertThat(notices.tellSessions()).isEqualTo(1);
    assertThat(notices.tellSessions()).isZero();
    assertThat(told())
        .containsExactly(line("여러 파일 가져오기가 끝났습니다. 파일 2개에서 2줄을 저장했고 실패는 1줄입니다. 가져오기 화면에서 확인해 주세요."));

    jdbcTemplate.update(
        "UPDATE import_session SET run_generation = run_generation + 1, stopped_reason ="
            + " 'PERMISSION_REVOKED' WHERE id = ?",
        id);
    assertThat(notices.tellSessions()).isEqualTo(1);
    assertThat(told().getLast()).contains("여러 파일 가져오기가 중간에 멈췄습니다.");
    jdbcTemplate.update(
        "UPDATE import_session SET run_generation = run_generation + 1, stopped_reason = ?"
            + " WHERE id = ?",
        ImportSessionRunner.STOPPED,
        id);
    assertThat(notices.tellSessions()).isZero();
  }

  @Test
  void 켜기_전에_시작한_묶음과_멈춘_사람에게는_알리지_않는다() throws Exception {
    session(customerCsv("C-1,가람,,,"));
    assertThat(notices.tellSessions()).isZero();

    session(customerCsv("C-2,나래,,,"));
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now() WHERE id = ?",
        agent.membership().getId());
    assertThat(notices.tellSessions()).isZero();
    assertThat(told()).isEmpty();
  }
}
