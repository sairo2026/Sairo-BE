package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.contract.checklist-enabled=true")
class ContractChecklistIntegrationTest extends ContractIntegrationTestBase {

  private static final String SETTING = "/api/offices/current/contract-checklist";

  private static String url(long contractId) {
    return "/api/contracts/" + contractId + "/checklist";
  }

  private ResultActions activate(String kinds, Cookie cookie) throws Exception {
    return mockMvc.perform(jsonPutAs(SETTING, "{\"activeKinds\":" + kinds + "}", cookie, null));
  }

  private ResultActions mark(long contractId, String kind, String state, long version, Cookie as)
      throws Exception {
    return mockMvc.perform(
        jsonPutAs(url(contractId) + "/" + kind, "{\"status\":\"" + state + "\"}", as, version));
  }

  private long signed() throws Exception {
    return createJeonse(property, today().plusDays(10), today().plusYears(2));
  }

  @Test
  void 처음에는_모두_꺼져_있고_대표가_켠_항목만_계약에_나온다() throws Exception {
    long contractId = signed();
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    mockMvc
        .perform(authedGet(SETTING, agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(
            jsonPath("$.items[*].kind")
                .value(contains("MOVE_OUT", "UTILITY_SETTLEMENT", "REPORT_FILING")))
        .andExpect(jsonPath("$.items[*].active").value(contains(false, false, false)))
        .andExpect(jsonPath("$.statutoryDeadline.provided").value(false))
        .andExpect(jsonPath("$.statutoryDeadline.message").value("법정 기한은 제공하지 않습니다."));
    mockMvc
        .perform(authedGet(url(contractId), agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));

    activate("[\"REPORT_FILING\"]", agent).andExpect(status().isForbidden());
    activate("[\"REPORT_FILING\",\"MOVE_OUT\"]", ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[*].active").value(contains(true, false, true)));
    mockMvc
        .perform(authedGet(url(contractId), agent))
        .andExpect(jsonPath("$.editable").value(true))
        .andExpect(jsonPath("$.items[*].kind").value(contains("MOVE_OUT", "REPORT_FILING")))
        .andExpect(jsonPath("$.items[0].status").value("OPEN"))
        .andExpect(jsonPath("$.items[0].version").value(1))
        .andExpect(jsonPath("$.items[0].recordedAt").value(nullValue()))
        .andExpect(jsonPath("$.statutoryDeadline.provided").value(false));
  }

  @Test
  void 확인하고_되돌린_기록이_남고_다시_보내도_한_번만_남으며_업무와_알림은_생기지_않는다() throws Exception {
    long contractId = signed();
    activate("[\"MOVE_OUT\",\"REPORT_FILING\"]", ownerCookie).andExpect(status().isOk());
    long tasks = longValue("SELECT count(*) FROM task WHERE office_id = ?", officeId);
    long followups =
        longValue("SELECT count(*) FROM contract_followup_task WHERE contract_id = ?", contractId);
    long version = contractVersion(contractId);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));

    mark(contractId, "MOVE_OUT", "DONE", 1, agent)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("DONE"))
        .andExpect(jsonPath("$.items[0].version").value(2))
        .andExpect(jsonPath("$.items[0].recordedByName").isNotEmpty())
        .andExpect(jsonPath("$.items[1].status").value("OPEN"));
    mark(contractId, "MOVE_OUT", "DONE", 1, agent)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].version").value(2));
    assertError(
        mark(contractId, "MOVE_OUT", "NOT_APPLICABLE", 1, ownerCookie), ErrorCode.VERSION_CONFLICT);
    mark(contractId, "MOVE_OUT", "OPEN", 2, ownerCookie)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("OPEN"))
        .andExpect(jsonPath("$.items[0].version").value(3));

    assertThat(
            longValue(
                "SELECT count(*) FROM contract_checklist_record WHERE contract_id = ?", contractId))
        .isEqualTo(2);
    assertThat(longValue("SELECT count(*) FROM task WHERE office_id = ?", officeId))
        .isEqualTo(tasks);
    assertThat(
            longValue(
                "SELECT count(*) FROM contract_followup_task WHERE contract_id = ?", contractId))
        .isEqualTo(followups);
    assertThat(contractVersion(contractId)).isEqualTo(version);
  }

  @Test
  void 항목을_껐다_켜도_확인_기록은_남고_꺼진_동안에는_바꿀_수_없다() throws Exception {
    long contractId = signed();
    activate("[\"UTILITY_SETTLEMENT\"]", ownerCookie).andExpect(status().isOk());
    mark(contractId, "UTILITY_SETTLEMENT", "DONE", 1, ownerCookie).andExpect(status().isOk());
    activate("[]", ownerCookie).andExpect(status().isOk());
    assertFieldError(
        mark(contractId, "UTILITY_SETTLEMENT", "OPEN", 2, ownerCookie), "kind", "NOT_ALLOWED");
    activate("[\"UTILITY_SETTLEMENT\"]", ownerCookie).andExpect(status().isOk());
    mockMvc
        .perform(authedGet(url(contractId), ownerCookie))
        .andExpect(jsonPath("$.items[0].status").value("DONE"));
  }

  @Test
  void 초안과_취소한_계약은_바꿀_수_없고_다른_사무소와_중개보조원은_볼_수_없다() throws Exception {
    long contractId = signed();
    activate("[\"MOVE_OUT\"]", ownerCookie).andExpect(status().isOk());
    for (String state : new String[] {"DRAFT", "CANCELLED", "VOID"}) {
      jdbcTemplate.update(
          "UPDATE contract SET contract_status = ? WHERE id = ?", state, contractId);
      mockMvc
          .perform(authedGet(url(contractId), ownerCookie))
          .andExpect(jsonPath("$.editable").value(false));
      assertError(
          mark(contractId, "MOVE_OUT", "DONE", 1, ownerCookie),
          ErrorCode.CONTRACT_ACTION_NOT_ALLOWED);
    }
    jdbcTemplate.update("UPDATE contract SET contract_status = 'SIGNED' WHERE id = ?", contractId);

    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    activate("[\"MOVE_OUT\"]", other).andExpect(status().isOk());
    assertError(mockMvc.perform(authedGet(url(contractId), other)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mark(contractId, "MOVE_OUT", "DONE", 1, other), ErrorCode.RESOURCE_NOT_FOUND);
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    mockMvc.perform(authedGet(url(contractId), deputy)).andExpect(status().isForbidden());
    mark(contractId, "MOVE_OUT", "DONE", 1, deputy).andExpect(status().isForbidden());
  }

  @Test
  void 없는_종류와_중복과_날짜_입력은_받지_않는다() throws Exception {
    long contractId = signed();
    assertFieldError(activate("[\"TAX\"]", ownerCookie), "activeKinds", "NOT_ALLOWED");
    assertFieldError(
        activate("[\"MOVE_OUT\",\"MOVE_OUT\"]", ownerCookie), "activeKinds", "INVALID_VALUE");
    assertFieldError(activate("\"MOVE_OUT\"", ownerCookie), "activeKinds", "TYPE_MISMATCH");
    activate("[\"REPORT_FILING\"]", ownerCookie).andExpect(status().isOk());
    assertFieldError(mark(contractId, "TAX", "DONE", 1, ownerCookie), "kind", "NOT_ALLOWED");
    assertFieldError(
        mark(contractId, "REPORT_FILING", "FILED", 1, ownerCookie), "status", "NOT_ALLOWED");
    mockMvc
        .perform(
            jsonPutAs(
                url(contractId) + "/REPORT_FILING",
                "{\"status\":\"DONE\",\"dueDate\":\"2027-01-01\"}",
                ownerCookie,
                1L))
        .andExpect(status().isBadRequest());
  }
}
