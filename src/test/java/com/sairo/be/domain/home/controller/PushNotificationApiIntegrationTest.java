package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.home.service.PushDeliveryService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.MemberNoticeWorker;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class PushNotificationApiIntegrationTest extends PropertyIntegrationTestBase {

  private static final String PREFERENCES = "/api/me/push-preferences";

  @Autowired private MemberNoticeWorker worker;
  @Autowired private PushDeliveryService deliveryService;

  private long notice(TestData.Staff to, Long officeId, String type, String target, Long targetId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO notification (office_id, recipient_user_id, notification_type, message,"
            + " target_type, target_id) VALUES (?, ?, ?, '합성 알림', ?, ?) RETURNING id",
        Long.class,
        officeId,
        to.user().getId(),
        type,
        target,
        targetId);
  }

  private ResultActions open(TestData.Staff staff, long id) throws Exception {
    return mockMvc.perform(
        jsonPostAs("/api/me/notifications/" + id + "/open", "", cookieOf(staff)));
  }

  private boolean read(long id) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT read_at IS NOT NULL FROM notification WHERE id = ?", Boolean.class, id));
  }

  @Test
  void 누른_알림은_읽음으로_바꾸고_갈_곳을_돌려준다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long customer = insertCustomer(office, owner.membership().getId(), "합성고객");
    long id = notice(owner, office, "ASSIGNEE_CHANGED", "CUSTOMER", customer);

    for (int i = 0; i < 2; i++) {
      open(owner, id)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.notificationId").value(id))
          .andExpect(jsonPath("$.available").value(true))
          .andExpect(jsonPath("$.type").value("ASSIGNEE_CHANGED"))
          .andExpect(jsonPath("$.targetType").value("CUSTOMER"))
          .andExpect(jsonPath("$.targetId").value(customer));
    }
    assertThat(read(id)).isTrue();
  }

  @Test
  void 남의_알림과_없는_알림은_같은_404다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    long id = notice(owner, owner.office().getId(), "SECURITY_ALERT", "NONE", null);

    String hidden = assertOpenFails(other, id).andReturn().getResponse().getContentAsString();
    String missing = assertOpenFails(other, 999_999).andReturn().getResponse().getContentAsString();

    assertThat(hidden.replaceAll("\"(traceId|timestamp|path|requestId)\":\"[^\"]*\"", ""))
        .isEqualTo(missing.replaceAll("\"(traceId|timestamp|path|requestId)\":\"[^\"]*\"", ""));
    assertThat(read(id)).isFalse();
  }

  private ResultActions assertOpenFails(TestData.Staff staff, long id) throws Exception {
    ResultActions result = open(staff, id);
    assertError(result, ErrorCode.RESOURCE_NOT_FOUND);
    return result;
  }

  @Test
  void 다른_사무소의_알림이나_볼_수_없는_대상이면_까닭만_알린다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff elsewhere = newStaff(OfficeMembershipRole.OWNER);
    long customer =
        insertCustomer(elsewhere.office().getId(), elsewhere.membership().getId(), "합성고객");
    long otherOffice =
        notice(agent, elsewhere.office().getId(), "ASSIGNEE_CHANGED", "CUSTOMER", customer);
    long wrongTarget =
        notice(agent, owner.office().getId(), "ASSIGNEE_CHANGED", "CUSTOMER", customer);
    long ownerOnly = notice(agent, owner.office().getId(), "PAYMENT", "SUBSCRIPTION", null);

    unavailable(open(agent, otherOffice), "OTHER_OFFICE");
    unavailable(open(agent, wrongTarget), "UNAVAILABLE");
    unavailable(open(agent, ownerOnly), "UNAVAILABLE");
  }

  private static void unavailable(ResultActions result, String reason) throws Exception {
    result
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(false))
        .andExpect(jsonPath("$.reason").value(reason))
        .andExpect(jsonPath("$.type").doesNotExist())
        .andExpect(jsonPath("$.targetType").value("NONE"))
        .andExpect(jsonPath("$.targetId").doesNotExist());
  }

  @Test
  void 푸시를_열지_않았으면_수신_설정은_조회와_변경_모두_404다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.AGENT));
    assertError(mockMvc.perform(authedGet(PREFERENCES, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
    for (String body :
        List.of("{\"categories\":{\"VISIT\":false}}", "{\"categories\":{\"NOPE\":true}}")) {
      assertError(
          mockMvc.perform(jsonPutAs(PREFERENCES, body, cookie, null)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertThat(jdbcTemplate.queryForList("SELECT * FROM app_user_push_preference")).isEmpty();
  }

  @Test
  void 설정이_없으면_푸시_작업이_없고_실행해도_아무것도_남기지_않는다() {
    worker.start();
    assertThat(worker.running()).isEmpty();
    assertThat(deliveryService.run()).isZero();
    assertThat(jdbcTemplate.queryForList("SELECT * FROM notification_feed_state")).isEmpty();
  }
}
