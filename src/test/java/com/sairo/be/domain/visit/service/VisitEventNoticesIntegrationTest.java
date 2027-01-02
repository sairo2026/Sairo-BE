package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class VisitEventNoticesIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private VisitEventNotices notices;

  private List<String> told(TestData.Staff staff) {
    return jdbcTemplate.queryForList(
        "SELECT notification_type || ' ' || message FROM notification WHERE recipient_user_id = ?"
            + " AND target_type = 'VISIT_COORDINATION' ORDER BY id",
        String.class,
        staff.user().getId());
  }

  private SecondRequest requestBy(RequestFixture f, TestData.Staff agent) throws Exception {
    return secondRequest(f, cookieOf(agent), "11:00", "11:30", 10, 16);
  }

  private void selectBy(RequestFixture f, long requestId) throws Exception {
    selectNow(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), requestId)
        .andExpect(status().isOk());
  }

  @Test
  void 신청은_담당자에게_확정은_신청자와_담당자에게_한_번씩_알린다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    requestBy(f, agent);
    assertThat(notices.run()).isZero();
    assertThat(told(f.owner())).isEmpty();

    SecondRequest request = secondRequest(f, cookieOf(agent), "13:00", "13:30", 10, 16);
    assertThat(notices.run()).isEqualTo(1);
    assertThat(notices.run()).isZero();
    assertThat(told(f.owner()))
        .containsExactly("VISIT_SCHEDULED 새 방문 신청이 들어왔습니다. 방문 조율에서 확인해 주세요.");
    assertThat(told(agent)).isEmpty();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT target_id FROM notification WHERE target_type = 'VISIT_COORDINATION'",
                Long.class))
        .containsExactly(request.coordinationId());

    selectBy(f, request.requestId());
    assertThat(notices.run()).isEqualTo(2);
    String confirmed = "VISIT_CONFIRMED 방문이 확정되었습니다. 방문 조율에서 시각을 확인해 주세요.";
    assertThat(told(f.owner())).hasSize(2).endsWith(confirmed);
    assertThat(told(agent)).containsExactly(confirmed);
    mockMvc.perform(authedGet("/api/notifications", f.cookie())).andExpect(status().isOk());
  }

  @Test
  void 알리기_전에_이미_확정된_신청은_확정만_알린다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    notices.run();
    SecondRequest request = requestBy(f, agent);
    selectBy(f, request.requestId());

    assertThat(notices.run()).isEqualTo(2);

    assertThat(told(f.owner()))
        .singleElement()
        .asString()
        .startsWith("VISIT_CONFIRMED ")
        .doesNotContain("신청");
    assertThat(told(agent)).singleElement().asString().startsWith("VISIT_CONFIRMED ");
    assertThat(notices.run()).isZero();
  }

  @Test
  void 취소는_취소한_사람을_빼고_알리고_시각_변경은_옛_방문의_취소를_알리지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    SecondRequest request = requestBy(f, agent);
    selectBy(f, request.requestId());
    notices.run();

    long change =
        submitChange(cookieOf(agent), scheduledItem(request.coordinationId()), "14:00", "14:30");
    notices.run();
    assertThat(told(f.owner()))
        .containsExactly("VISIT_SCHEDULED 방문 시각을 바꾸는 신청이 들어왔습니다. 방문 조율에서 확인해 주세요.");
    selectBy(f, change);
    notices.run();
    assertThat(told(f.owner()))
        .hasSize(2)
        .endsWith("VISIT_CONFIRMED 바뀐 방문 시각이 확정되었습니다. 방문 조율에서 시각을 확인해 주세요.");

    cancel(f.cookie(), request.coordinationId(), "{\"reason\":\"합성 사유 원문\"}")
        .andExpect(status().isOk());
    notices.run();
    assertThat(told(f.owner())).hasSize(2);
    assertThat(told(agent))
        .hasSize(2)
        .last()
        .asString()
        .startsWith("VISIT_RESCHEDULE_NEEDED ")
        .doesNotContain("합성");
  }

  @Test
  void 사무소를_떠난_사람에게는_알리지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    TestData.Staff agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    notices.run();
    SecondRequest request = requestBy(f, agent);
    selectBy(f, request.requestId());
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now() WHERE id = ?",
        agent.membership().getId());

    assertThat(notices.run()).isEqualTo(1);
    assertThat(told(agent)).isEmpty();
  }

  @Test
  void 두_서버가_함께_돌아도_한_번만_알린다() throws Exception {
    RequestFixture f = requestFixture();
    Cookie agent = cookieOf(staffIn(f.owner().office(), OfficeMembershipRole.AGENT));
    notices.run();
    secondRequest(f, agent, "11:00", "11:30", 10, 16);
    secondRequest(f, agent, "13:00", "13:30", 10, 16);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      int total = 0;
      for (var run :
          executor.invokeAll(
              List.<Callable<Integer>>of(() -> notices.run(), () -> notices.run()))) {
        total += run.get();
      }
      assertThat(total).isEqualTo(2);
    }
    assertThat(told(f.owner())).hasSize(2);
  }
}
