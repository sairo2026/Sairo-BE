package com.sairo.be.domain.home.controller;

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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class TaskKeywordSearchIntegrationTest extends CustomerIntegrationTestBase {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private TestData.Staff owner;
  private TestData.Staff agent;
  private TestData.Staff deputy;
  private Cookie ownerCookie;
  private long contractPrep;
  private long visitPlan;
  private long callTask;
  private long percentTask;

  @BeforeEach
  void setUp() throws Exception {
    owner = newStaff(OfficeMembershipRole.OWNER);
    agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    ownerCookie = cookieOf(owner);
    contractPrep = create(ownerCookie, agent, "계약서 준비", "서류 확인");
    visitPlan = create(ownerCookie, deputy, "임장 일정", "계약서 사본 챙기기");
    callTask = create(ownerCookie, deputy, "Call BOB", null);
    percentTask = create(ownerCookie, owner, "잔금 100% 확인", "a_b 표기");
  }

  private long create(Cookie cookie, TestData.Staff assignee, String title, String memo)
      throws Exception {
    var body = JSON.createObjectNode();
    body.put("title", title);
    body.put("assigneeMembershipId", assignee.membership().getId());
    body.put("dueDate", LocalDate.now().plusDays(1).toString());
    if (memo != null) {
      body.put("memo", memo);
    }
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/tasks", body.toString(), cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("taskId")
        .longValue();
  }

  private MockHttpServletRequestBuilder list(Cookie cookie, String... params) {
    MockHttpServletRequestBuilder builder = authedGet("/api/tasks", cookie);
    for (int i = 0; i < params.length; i += 2) {
      builder.param(params[i], params[i + 1]);
    }
    return builder;
  }

  private List<Long> idsOf(Cookie cookie, String... params) throws Exception {
    JsonNode body =
        AuthFlowSupport.json(
            mockMvc.perform(list(cookie, params)).andExpect(status().isOk()).andReturn());
    List<Long> ids = new ArrayList<>();
    body.get("items").forEach(item -> ids.add(item.get("taskId").longValue()));
    assertThat(body.get("totalElements").longValue()).isEqualTo(ids.size());
    return ids;
  }

  @Test
  void q가_없거나_공백뿐이면_기존_목록과_같다() throws Exception {
    assertThat(idsOf(ownerCookie))
        .containsExactlyInAnyOrder(contractPrep, visitPlan, callTask, percentTask);
    assertThat(idsOf(ownerCookie, "q", "   "))
        .containsExactlyInAnyOrder(contractPrep, visitPlan, callTask, percentTask);
  }

  @Test
  void q는_제목과_메모에_부분_일치하고_대소문자를_가리지_않는다() throws Exception {
    assertThat(idsOf(ownerCookie, "q", "계약서")).containsExactlyInAnyOrder(contractPrep, visitPlan);
    assertThat(idsOf(ownerCookie, "q", " 계약서 ")).containsExactlyInAnyOrder(contractPrep, visitPlan);
    assertThat(idsOf(ownerCookie, "q", "서류")).containsExactly(contractPrep);
    assertThat(idsOf(ownerCookie, "q", "사본")).containsExactly(visitPlan);
    assertThat(idsOf(ownerCookie, "q", "call bob")).containsExactly(callTask);
    assertThat(idsOf(ownerCookie, "q", "CALL")).containsExactly(callTask);
    assertThat(idsOf(ownerCookie, "q", "없는말")).isEmpty();
  }

  @Test
  void q의_와일드카드_문자는_글자로만_비교한다() throws Exception {
    assertThat(idsOf(ownerCookie, "q", "%")).containsExactly(percentTask);
    assertThat(idsOf(ownerCookie, "q", "100%")).containsExactly(percentTask);
    assertThat(idsOf(ownerCookie, "q", "_")).containsExactly(percentTask);
    assertThat(idsOf(ownerCookie, "q", "a_b")).containsExactly(percentTask);
    assertThat(idsOf(ownerCookie, "q", "a%b")).isEmpty();
    assertThat(idsOf(ownerCookie, "q", "\\")).isEmpty();
  }

  @Test
  void q는_다른_필터와_함께_쓰면_모두_만족하는_업무만_준다() throws Exception {
    assertThat(
            idsOf(
                ownerCookie,
                "q",
                "계약서",
                "assigneeMembershipId",
                String.valueOf(agent.membership().getId())))
        .containsExactly(contractPrep);
    assertThat(idsOf(ownerCookie, "q", "계약서", "status", "DONE")).isEmpty();
    assertThat(idsOf(ownerCookie, "q", "계약서", "status", "TODO", "sourceType", "MANUAL"))
        .containsExactlyInAnyOrder(contractPrep, visitPlan);
    assertThat(idsOf(ownerCookie, "q", "계약서", "sourceType", "VISIT")).isEmpty();
  }

  @Test
  void 중개보조원은_q와_상관없이_본인_담당_업무만_본다() throws Exception {
    Cookie deputyCookie = cookieOf(deputy);
    assertThat(idsOf(deputyCookie, "q", "계약서")).containsExactly(visitPlan);
    assertThat(idsOf(deputyCookie, "q", "서류")).isEmpty();
    assertThat(idsOf(deputyCookie, "q", "잔금")).isEmpty();
    assertThat(idsOf(deputyCookie, "q", "call")).containsExactly(callTask);
    assertThat(idsOf(deputyCookie)).containsExactlyInAnyOrder(visitPlan, callTask);
    assertError(
        mockMvc.perform(
            list(
                deputyCookie,
                "q",
                "서류",
                "assigneeMembershipId",
                String.valueOf(agent.membership().getId()))),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void q는_다른_사무소의_같은_제목을_찾지_않는다() throws Exception {
    TestData.Staff otherOwner = newStaff(OfficeMembershipRole.OWNER);
    Cookie otherCookie = cookieOf(otherOwner);
    long foreign = create(otherCookie, otherOwner, "계약서 준비", "서류 확인");
    assertThat(idsOf(ownerCookie, "q", "계약서")).doesNotContain(foreign);
    assertThat(idsOf(otherCookie, "q", "계약서")).containsExactly(foreign);
    assertThat(idsOf(otherCookie, "q", "서류")).containsExactly(foreign);
  }

  @Test
  void q의_길이_경계와_쪽_나누기와_인증을_검증한다() throws Exception {
    assertThat(idsOf(ownerCookie, "q", "가".repeat(100))).isEmpty();
    assertFieldError(mockMvc.perform(list(ownerCookie, "q", "가".repeat(101))), "q", "TOO_LONG");
    mockMvc
        .perform(list(ownerCookie, "q", "계약서", "page", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.page").value(1));
    assertFieldError(
        mockMvc.perform(list(ownerCookie, "q", "계약서", "size", "10")), "size", "NOT_ALLOWED");
    assertError(mockMvc.perform(list(null, "q", "계약서")), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 정수_상한을_넘는_오프셋의_쪽은_빈_쪽과_전체_건수를_준다() throws Exception {
    for (String page : new String[] {"21474837", "2147483647"}) {
      mockMvc
          .perform(list(ownerCookie, "q", "계약서", "page", page, "size", "100"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items.length()").value(0))
          .andExpect(jsonPath("$.totalElements").value(2));
      mockMvc
          .perform(list(ownerCookie, "page", page, "size", "100"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items.length()").value(0))
          .andExpect(jsonPath("$.totalElements").value(4));
    }
  }
}
