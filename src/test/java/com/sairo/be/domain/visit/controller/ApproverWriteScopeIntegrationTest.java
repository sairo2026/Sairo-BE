package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ApproverAccountTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ApproverWriteScopeIntegrationTest extends ApproverAccountTestBase {

  private List<Map<String, Object>> conditionRows(long approvalId) {
    return jdbcTemplate.queryForList(
        "SELECT id, version_no, status, applies_from, applies_until, max_visits_per_day,"
            + " min_gap_minutes, min_lead_minutes, single_visit_max_minutes, grouping_preference,"
            + " source, recorded_by_membership_id, registered_at, superseded_at,"
            + " entered_by_profile_id FROM visit_approver_condition WHERE approval_id = ? ORDER BY"
            + " id",
        approvalId);
  }

  private List<Map<String, Object>> windowRows(long approvalId) {
    return jdbcTemplate.queryForList(
        "SELECT w.id, w.condition_id, w.window_type, w.weekday, w.window_date, w.starts_time,"
            + " w.ends_time, w.is_exception FROM visit_approver_condition_window w JOIN"
            + " visit_approver_condition c ON c.id = w.condition_id WHERE c.approval_id = ? ORDER"
            + " BY w.id",
        approvalId);
  }

  private List<Map<String, Object>> preferredRows() {
    return jdbcTemplate.queryForList(
        "SELECT id, approval_id, broker_membership_id, designated_via_link_id,"
            + " designated_via_profile_id, source_request_id, source_schedule_item_id,"
            + " designated_at, released_at, released_via_link_id, released_via_profile_id FROM"
            + " visit_preferred_broker ORDER BY id");
  }

  private long linkedCount(long profileId, long approvalId) {
    return count(
        "SELECT count(*) FROM approver_profile_approval WHERE profile_id = ? AND approval_id = ?"
            + " AND status = 'LINKED'",
        profileId,
        approvalId);
  }

  private static String preferBody(Long requestId, Long itemId) {
    StringBuilder body = new StringBuilder("{");
    if (requestId != null) {
      body.append("\"sourceRequestId\":").append(requestId).append(',');
    }
    if (itemId != null) {
      body.append("\"sourceScheduleItemId\":").append(itemId).append(',');
    }
    return body.append("\"acknowledgedNoticeVersion\":\"")
        .append(NOTICE_VERSION)
        .append("\"}")
        .toString();
  }

  @Test
  void 승인자_세션으로_연결되지_않은_출입승인의_조건을_쓰면_404이고_조건_행이_그대로다() throws Exception {
    RequestFixture mine = requestFixture();
    RequestFixture other = requestFixture();
    Cookie cookie = claim(issueApproverToken(mine.cookie(), mine.propertyId(), mine.approvalId()));
    assertThat(linkedCount(profileId(), other.approvalId())).isZero();
    List<Map<String, Object>> conditionsBefore = conditionRows(other.approvalId());
    List<Map<String, Object>> windowsBefore = windowRows(other.approvalId());
    long acksBefore = count("SELECT count(*) FROM consent_guest_notice_ack");
    assertThat(conditionsBefore).hasSize(1);
    assertThat(windowsBefore).isNotEmpty();

    String target = portalApproval(other.approvalId());
    assertError(
        mockMvc.perform(jsonPutAs(target + "/conditions", conditionJson(false), cookie, null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            jsonPostAs(target + "/conditions/impact-preview", conditionJson(false), cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(conditionRows(other.approvalId())).isEqualTo(conditionsBefore);
    assertThat(windowRows(other.approvalId())).isEqualTo(windowsBefore);
    assertThat(count("SELECT count(*) FROM consent_guest_notice_ack")).isEqualTo(acksBefore);

    mockMvc
        .perform(
            jsonPutAs(
                portalApproval(mine.approvalId()) + "/conditions",
                conditionJson(false),
                cookie,
                null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.approvalId").value(mine.approvalId()))
        .andExpect(jsonPath("$.versionNo").value(2));
    assertThat(conditionRows(other.approvalId())).isEqualTo(conditionsBefore);
    assertThat(windowRows(other.approvalId())).isEqualTo(windowsBefore);
  }

  @Test
  void 승인자_링크로_조건을_저장하면_링크의_출입승인만_바뀌고_다른_출입승인의_조건_행은_그대로다() throws Exception {
    RequestFixture mine = requestFixture();
    RequestFixture other = requestFixture();
    String token = issueApproverToken(mine.cookie(), mine.propertyId(), mine.approvalId());
    issueApproverToken(other.cookie(), other.propertyId(), other.approvalId());
    List<Map<String, Object>> conditionsBefore = conditionRows(other.approvalId());
    List<Map<String, Object>> windowsBefore = windowRows(other.approvalId());
    assertThat(conditionsBefore).hasSize(1);

    mockMvc
        .perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.approvalId").value(mine.approvalId()))
        .andExpect(jsonPath("$.versionNo").value(2));

    assertThat(conditionRows(mine.approvalId())).hasSize(2);
    assertThat(conditionRows(other.approvalId())).isEqualTo(conditionsBefore);
    assertThat(windowRows(other.approvalId())).isEqualTo(windowsBefore);
  }

  @Test
  void 잘못된_만료_폐기_승인자_링크로_조건을_쓰면_404이고_조건_행이_그대로다() throws Exception {
    RequestFixture f = requestFixture();
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    List<Map<String, Object>> conditionsBefore = conditionRows(f.approvalId());
    List<Map<String, Object>> windowsBefore = windowRows(f.approvalId());
    long acksBefore = count("SELECT count(*) FROM consent_guest_notice_ack");
    assertThat(conditionsBefore).hasSize(1);

    assertError(
        mockMvc.perform(
            jsonPutAs(conditionsUrl("no-such-token"), conditionJson(false), null, null)),
        ErrorCode.PUBLIC_LINK_NOT_FOUND);
    assertThat(conditionRows(f.approvalId())).isEqualTo(conditionsBefore);

    jdbcTemplate.update(
        "UPDATE visit_approver_property_link SET expires_at = now() - interval '1 minute' WHERE"
            + " approval_id = ?",
        f.approvalId());
    assertError(
        mockMvc.perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null)),
        ErrorCode.PUBLIC_LINK_EXPIRED);
    assertThat(conditionRows(f.approvalId())).isEqualTo(conditionsBefore);

    jdbcTemplate.update(
        "UPDATE visit_approver_property_link SET expires_at = now() + interval '1 day',"
            + " revoked_at = now() WHERE approval_id = ?",
        f.approvalId());
    assertError(
        mockMvc.perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null)),
        ErrorCode.PUBLIC_LINK_NOT_FOUND);

    assertThat(conditionRows(f.approvalId())).isEqualTo(conditionsBefore);
    assertThat(windowRows(f.approvalId())).isEqualTo(windowsBefore);
    assertThat(count("SELECT count(*) FROM consent_guest_notice_ack")).isEqualTo(acksBefore);
  }

  @Test
  void 승인자_링크로_다른_출입승인의_신청이나_방문을_근거로_선호_중개사를_지정하면_404이고_행이_그대로다() throws Exception {
    CompletedVisit mine = completedVisit();
    CompletedVisit other = completedVisit();
    long mineApproval = mine.s().base().approvalId();
    long otherApproval = other.s().base().approvalId();
    mockMvc
        .perform(
            jsonPostAs(
                linkUrl(other.token()) + "/preferred-brokers",
                preferBody(other.s().requestId(), null),
                null))
        .andExpect(status().isCreated());
    List<Map<String, Object>> before = preferredRows();
    assertThat(before).hasSize(1);
    assertThat(before.get(0).get("approval_id")).isEqualTo(otherApproval);

    String url = linkUrl(mine.token()) + "/preferred-brokers";
    assertError(
        mockMvc.perform(jsonPostAs(url, preferBody(other.s().requestId(), null), null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(url, preferBody(null, other.itemId()), null)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(preferredRows()).isEqualTo(before);
    assertThat(
            count(
                "SELECT count(*) FROM visit_preferred_broker WHERE approval_id = ?", mineApproval))
        .isZero();

    mockMvc
        .perform(jsonPostAs(url, preferBody(mine.s().requestId(), null), null))
        .andExpect(status().isCreated());
    assertThat(
            count(
                "SELECT count(*) FROM visit_preferred_broker WHERE approval_id = ?", mineApproval))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id, approval_id, broker_membership_id, designated_via_link_id,"
                    + " designated_via_profile_id, source_request_id, source_schedule_item_id,"
                    + " designated_at, released_at, released_via_link_id, released_via_profile_id"
                    + " FROM visit_preferred_broker WHERE approval_id = ? ORDER BY id",
                otherApproval))
        .isEqualTo(before);
  }

  @Test
  void 승인자_세션으로_다른_출입승인의_신청이나_방문을_근거로_선호_중개사를_지정하면_404이고_행이_그대로다() throws Exception {
    CompletedVisit mine = completedVisit();
    CompletedVisit other = completedVisit();
    long mineApproval = mine.s().base().approvalId();
    long otherApproval = other.s().base().approvalId();
    mockMvc
        .perform(
            jsonPostAs(
                linkUrl(other.token()) + "/preferred-brokers",
                preferBody(other.s().requestId(), null),
                null))
        .andExpect(status().isCreated());
    Cookie cookie = claim(mine.token());
    long profile = profileId();
    assertThat(linkedCount(profile, otherApproval)).isZero();
    List<Map<String, Object>> before = preferredRows();
    assertThat(before).hasSize(1);

    String own = portalApproval(mineApproval) + "/preferred-brokers";
    assertError(
        mockMvc.perform(jsonPostAs(own, preferBody(other.s().requestId(), null), cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(own, preferBody(null, other.itemId()), cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    String unlinked = portalApproval(otherApproval) + "/preferred-brokers";
    assertError(
        mockMvc.perform(jsonPostAs(unlinked, preferBody(other.s().requestId(), null), cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs(unlinked, preferBody(null, other.itemId()), cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(preferredRows()).isEqualTo(before);
    assertThat(
            count(
                "SELECT count(*) FROM visit_preferred_broker WHERE designated_via_profile_id = ?",
                profile))
        .isZero();

    mockMvc
        .perform(jsonPostAs(own, preferBody(mine.s().requestId(), null), cookie))
        .andExpect(status().isCreated());
    assertThat(
            count(
                "SELECT count(*) FROM visit_preferred_broker WHERE approval_id = ? AND"
                    + " designated_via_profile_id = ?",
                mineApproval,
                profile))
        .isEqualTo(1);
    assertThat(preferredRows().subList(0, 1)).isEqualTo(before);
  }
}
