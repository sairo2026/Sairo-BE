package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordScopeSettingIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/offices/current/record-scope";

  private TestData.Staff owner;
  private TestData.Staff narrow;
  private TestData.Staff wide;
  private Cookie cookie;
  private long office;

  @BeforeEach
  void members() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    narrow = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    wide = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(owner);
    office = owner.office().getId();
  }

  private static long id(TestData.Staff staff) {
    return staff.membership().getId();
  }

  private String exceptWide() {
    return "{\"staffScope\":\"ASSIGNED_AND_SHARED\",\"members\":[{\"membershipId\":"
        + id(wide)
        + ",\"staffScope\":\"ALL\"}]}";
  }

  private ResultActions save(String body, long version, Cookie who) throws Exception {
    return mockMvc.perform(
        jsonPutAs(URL, body, who, null).header("If-Match", String.valueOf(version)));
  }

  private JsonNode ok(ResultActions result) throws Exception {
    return AuthFlowSupport.json(result.andExpect(status().isOk()).andReturn());
  }

  private static JsonNode member(JsonNode items, long membershipId) {
    return items
        .valueStream()
        .filter(item -> item.get("membershipId").longValue() == membershipId)
        .findFirst()
        .orElseThrow();
  }

  private String myScope(TestData.Staff staff) throws Exception {
    return ok(mockMvc.perform(authedGet("/api/work/features", cookieOf(staff))))
        .get("myRecordScope")
        .asString();
  }

  @Test
  void 저장하기_전에는_ALL이고_직원별_값은_비어_있다() throws Exception {
    JsonNode setting = ok(mockMvc.perform(authedGet(URL, cookie)));
    assertThat(setting.get("staffScope").asString()).isEqualTo("ALL");
    assertThat(setting.get("version").longValue()).isEqualTo(1);
    assertThat(setting.get("changedByMembershipId").isNull()).isTrue();
    assertThat(setting.get("members")).hasSize(2);
    assertThat(member(setting.get("members"), id(narrow)).get("staffScope").isNull()).isTrue();
    assertThat(member(setting.get("members"), id(narrow)).get("effectiveScope").asString())
        .isEqualTo("ALL");
    assertThat(myScope(narrow)).isEqualTo("ALL");
  }

  @Test
  void 저장하면_다음_요청부터_직원마다_다르게_적용되고_되돌리면_다시_보인다() throws Exception {
    long theirs = insertCustomer(office, id(owner), "대표 고객");
    JsonNode saved = ok(save(exceptWide(), 1, cookie));
    assertThat(saved.get("version").longValue()).isEqualTo(2);
    assertThat(saved.get("changedByMembershipId").longValue()).isEqualTo(id(owner));
    assertThat(saved.get("changedByName").asString()).isNotBlank();
    assertThat(member(saved.get("members"), id(narrow)).get("effectiveScope").asString())
        .isEqualTo("ASSIGNED_AND_SHARED");
    assertThat(member(saved.get("members"), id(wide)).get("effectiveScope").asString())
        .isEqualTo("ALL");

    String customer = "/api/customers/" + theirs;
    assertError(
        mockMvc.perform(authedGet(customer, cookieOf(narrow))), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc.perform(authedGet(customer, cookieOf(wide))).andExpect(status().isOk());
    mockMvc.perform(authedGet(customer, cookie)).andExpect(status().isOk());
    assertThat(myScope(narrow)).isEqualTo("ASSIGNED_AND_SHARED");
    assertThat(myScope(wide)).isEqualTo("ALL");
    assertThat(myScope(owner)).isEqualTo("ALL");

    ok(save("{\"staffScope\":\"ALL\",\"members\":[]}", 2, cookie));
    mockMvc.perform(authedGet(customer, cookieOf(narrow))).andExpect(status().isOk());
  }

  @Test
  void 사무소_기본이_ALL이어도_한_직원만_좁힐_수_있다() throws Exception {
    long theirs = insertCustomer(office, id(owner), "대표 고객");
    ok(
        save(
            "{\"staffScope\":\"ALL\",\"members\":[{\"membershipId\":"
                + id(narrow)
                + ",\"staffScope\":\"ASSIGNED_AND_SHARED\"}]}",
            1,
            cookie));
    assertError(
        mockMvc.perform(authedGet("/api/customers/" + theirs, cookieOf(narrow))),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(authedGet("/api/customers/" + theirs, cookieOf(wide)))
        .andExpect(status().isOk());
  }

  @Test
  void 버전이_다르면_거절하고_바꾼_사람과_앞뒤_값을_남긴다() throws Exception {
    ok(save(exceptWide(), 1, cookie));
    assertError(save(exceptWide(), 1, cookie), ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(2));
    assertThat(ok(save(exceptWide(), 2, cookie)).get("version").longValue()).isEqualTo(2);
    assertFieldError(
        mockMvc.perform(jsonPutAs(URL, exceptWide(), cookie, null)), "If-Match", "REQUIRED");

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT changed_by_membership_id || '|' || version || '|' || (before_value ->>"
                    + " 'staffScope') || '|' || (after_value ->> 'staffScope') || '|' ||"
                    + " jsonb_array_length(after_value -> 'members') FROM"
                    + " office_record_scope_history",
                String.class))
        .containsExactly(id(owner) + "|2|ALL|ASSIGNED_AND_SHARED|1");
  }

  @Test
  void 대표만_쓰고_다른_사무소의_직원은_고를_수_없다() throws Exception {
    for (TestData.Staff staff :
        List.of(narrow, staffIn(owner.office(), OfficeMembershipRole.DEPUTY))) {
      mockMvc.perform(authedGet(URL, cookieOf(staff))).andExpect(status().isForbidden());
      save(exceptWide(), 1, cookieOf(staff)).andExpect(status().isForbidden());
      mockMvc
          .perform(jsonPostAs(URL + "/preview", exceptWide(), cookieOf(staff)))
          .andExpect(status().isForbidden());
    }
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertFieldError(save(exceptWide(), 1, other), "members", "NOT_ALLOWED");
    assertFieldError(save("{\"staffScope\":\"ALL\"}", 1, cookie), "members", "TYPE_MISMATCH");
    assertFieldError(
        save("{\"staffScope\":\"MINE\",\"members\":[]}", 1, cookie), "staffScope", "NOT_ALLOWED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM office_record_scope", Long.class))
        .isZero();
  }

  @Test
  void 미리보기는_저장하지_않고_새로_보이지_않게_되는_건수만_준다() throws Exception {
    insertCustomer(office, id(narrow), "내 고객");
    long shared = insertCustomer(office, id(owner), "공유 고객");
    long merged = insertCustomer(office, id(owner), "합친 고객");
    long hidden = insertCustomer(office, id(wide), "남의 고객");
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        hidden,
        merged,
        id(owner));
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'CUSTOMER', ?, ?, ?, now())",
        office,
        shared,
        id(narrow),
        id(owner));
    createProperty(cookie, "대표 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, status, due_date, source_type)"
            + " SELECT ?, '업무', ?, 'TODO', DATE '2027-01-10', 'MANUAL' FROM generate_series(1, 501)",
        office,
        id(owner));

    String raw =
        mockMvc
            .perform(jsonPostAs(URL + "/preview", exceptWide(), cookie))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(raw).doesNotContain("고객", "매물", "010");
    JsonNode items =
        ok(mockMvc.perform(jsonPostAs(URL + "/preview", exceptWide(), cookie))).get("items");
    assertThat(items).hasSize(2);
    JsonNode counts = member(items, id(narrow)).get("hidden");
    assertThat(counts.get("customers").get("count").intValue()).isEqualTo(1);
    assertThat(counts.get("customers").get("orMore").booleanValue()).isFalse();
    assertThat(counts.get("properties").get("count").intValue()).isEqualTo(1);
    assertThat(counts.get("contracts").get("count").intValue()).isZero();
    assertThat(counts.get("tasks").get("count").intValue()).isEqualTo(500);
    assertThat(counts.get("tasks").get("orMore").booleanValue()).isTrue();
    assertThat(member(items, id(wide)).get("hidden").isNull()).isTrue();
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM office_record_scope", Long.class))
        .isZero();
  }
}
